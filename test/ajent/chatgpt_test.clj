(ns ajent.chatgpt-test
  (:require [ajent.agent :as agent]
            [ajent.cli :as cli]
            [ajent.chatgpt.oauth :as oauth]
            [ajent.chatgpt.plan :as plan]
            [ajent.chatgpt.session :as session]
            [ajent.chatgpt.vault :as vault]
            [ajent.tools :as tools]
            [clj-http.client :as http]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]])
  (:import [java.io ByteArrayInputStream BufferedReader StringReader]
           [java.net URI]
           [java.nio.file Files]
           [java.security KeyPairGenerator Signature]
           [java.util Base64]))

(defn- isolated [f]
  (let [root (Files/createTempDirectory "ajent-tests" (make-array java.nio.file.attribute.FileAttribute 0))]
    (try
      (binding [vault/*directory* root vault/*password* (char-array "dummy-local-passphrase")]
        (f))
      (finally
        (doseq [file (reverse (file-seq (.toFile root)))] (.delete file))))))

(defn- b64 [bytes] (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bytes))
(defn- part [m] (b64 (.getBytes (json/write-str m) "UTF-8")))

(deftest signed-identity
  (let [pair (.generateKeyPair (doto (KeyPairGenerator/getInstance "RSA") (.initialize 2048)))
        key (.getPublic pair)
        jwk {:kty "RSA" :kid "test" :n (b64 (.toByteArray (.getModulus key)))
             :e (b64 (.toByteArray (.getPublicExponent key)))}
        sign (fn [fields]
               (let [input (str (part {:kid "test" :alg "RS256"}) "." (part fields))
                     signer (doto (Signature/getInstance "SHA256withRSA")
                              (.initSign (.getPrivate pair)) (.update (.getBytes input "US-ASCII")))]
                 (str input "." (b64 (.sign signer)))))
        claims {:iss oauth/issuer :sub "alice" :aud "client" :nonce "nonce"
                :iat (oauth/now) :exp (+ (oauth/now) 90)}]
    (with-redefs [http/get (fn [url _]
                             {:status 200 :body (json/write-str
                                                (if (str/ends-with? url "/keys")
                                                  {:keys [jwk]}
                                                  {:issuer oauth/issuer :jwks_uri (str oauth/issuer "/keys")}))})]
      (is (= "alice" (:sub (oauth/verify-id! (sign claims) "client" "nonce"))))
      (doseq [bad [{:aud "wrong"} {:exp 1} {:nonce "other"} {:iss "wrong"} {:sub ""}]]
        (is (thrown? Exception (oauth/verify-id! (sign (merge claims bad)) "client" "nonce"))))
      (is (thrown? Exception (oauth/verify-id! (str (sign claims) "bad") "client" "nonce"))))))

(deftest browser-loopback
  (let [open (fn [url]
               (let [{:strs [state redirect_uri code_challenge_method client_id agent_name_hint]}
                     (#'oauth/parse-query (.getRawQuery (URI. url)))]
                 (is (= "S256" code_challenge_method))
                 (is (= oauth/registration client_id))
                 (is (= "aJent" agent_name_hint))
                 (is (= "127.0.0.1" (.getHost (URI. redirect_uri))))
                 (is (= 400 (:status (http/get (str redirect_uri "?state=wrong&code=bad")
                                               {:throw-exceptions false}))))
                 (is (= 200 (:status (http/get (str redirect_uri "?code=good&client_id=issued&state=" state)))))))]
    (with-redefs-fn {#'oauth/open-browser! open}
      (fn []
        (let [[nonce form] (#'oauth/authorize "host" nil false)]
          (is (seq nonce))
          (is (= "issued" (:client_id form)))
          (is (= "good" (:code form)))
          (is (= 43 (count (:code_verifier form)))))))
    (is (thrown? Exception (#'oauth/parse-query "state=x&state=y")))
    (is (not (oauth/permitted? "openid profile")))
    (is (oauth/permitted? "openid chatgpt.tokens.use.direct"))))

(def sample {:access "dummy-sensitive-value" :client "client-1" :sub "user1" :refresh "rotating"
             :expires 0 :scope "openid chatgpt.tokens.use.direct"})

(deftest encrypted-sessions-and-rotation
  (isolated
   (fn []
     (let [calls (atom 0)]
       (with-redefs [oauth/login! (fn [_ old] (or old sample))
                     oauth/refresh! (fn [old] (swap! calls inc)
                                      (assoc old :access "fresh" :expires (+ (oauth/now) 3600)))
                     oauth/revoke! (constantly true)]
         (session/login! nil)
         (is (= "default" (session/selected)))
         (let [path (.resolve vault/*directory* "sessions.p12")]
           (is (not (str/includes? (String. (Files/readAllBytes path) "ISO-8859-1") (:access sample))))
           (binding [vault/*password* (char-array "wrong passphrase")]
             (is (thrown? Exception (session/selected)))))
         (let [requests (mapv (fn [_] (future (session/access! "default"))) (range 3))]
           (is (= ["fresh" "fresh" "fresh"] (mapv deref requests)))
           (is (= 1 @calls)))
         (with-redefs [oauth/login! (fn [_ _] (assoc sample :client "client-2" :sub "user2"))]
           (session/login! "work"))
         (is (= "work" (session/selected)))
         (session/logout! "work")
         (is (thrown? Exception (session/selected)))
         (is (= "fresh" (session/access! "default")))
         (session/logout! "default")
         (is (thrown? Exception (session/access! "default"))))))))

(deftest no-api-key-fallback
  (with-redefs-fn {#'cli/environment-value (fn [_] (throw (AssertionError. "API key lookup")))}
    (fn []
      (let [cfg (cli/parse-args ["--provider" "chatgpt" "--model" "available" "--no-tools"])]
        (is (= "chatgpt-plan" (:api cfg)))
        (is (nil? (:api-key cfg)))
        (is (:no-tools cfg)))))
  (is (thrown? IllegalArgumentException
               (cli/parse-args ["--provider" "chatgpt" "--model" "x" "--temperature" "0.2"])))
  (with-redefs [session/access! (constantly "fake")
                session/selected (constantly "default")
                http/get (fn [url _]
                           (is (= "https://api.openai.com/v1/models" url))
                           {:status 200 :body (json/write-str
                                               {:models [{:visibility "hide" :slug "hidden"}
                                                         {:visibility "list" :slug "shown"}]})})]
    (is (= ["shown"] (mapv :slug (plan/models "default"))))
    (is (thrown? Exception (plan/prepare {:model-name "hidden"})))))

(defn- event [item] (str "data: " (json/write-str item) "\r\n\r\n"))
(defn- completed [items]
  (event {:type "response.completed" :response {:status "completed" :output items}}))
(defn- stream [s] (ByteArrayInputStream. (.getBytes s "UTF-8")))

(deftest stream-and-tools
  (let [requests (atom [])
        call {:type "function_call" :namespace "ajent" :name "lookup" :call_id "abc" :arguments "{}"}
        answer {:type "message" :role "assistant" :content [{:type "output_text" :text "hello"}]}
        post (fn [url opts]
               (is (= "https://api.openai.com/v1/responses" url))
               (is (= "Bearer fake" (get-in opts [:headers "Authorization"])))
               (let [n (count (swap! requests conj (json/read-str (:body opts) :key-fn keyword)))]
                 {:status 200
                  :body (stream (if (= n 1) (completed [call])
                                    (str ": ping\n\nevent: delta\n"
                                         (event {:type "response.output_text.delta" :delta "hel"})
                                         (event {:type "response.output_text.delta" :delta "lo"})
                                         (completed [answer]))))}))]
    (with-redefs [http/post post session/access! (constantly "fake")
                  tools/get-tools (constantly [{:type "function" :function {:name "lookup"}}])
                  tools/original-tool-name identity tools/handle-tool-call (constantly {:content "found"})]
      (let [cfg {:api "chatgpt-plan" :model-name "some-slug" :max-tokens 1}
            printed (with-out-str (agent/run-agent cfg "rules" [{:role "user" :content "ask"}] 3))
            [first-body second-body] @requests]
        (is (= 1 (count (re-seq #"hello" printed))))
        (is (= "rules" (:instructions first-body)))
        (is (true? (:stream first-body)))
        (is (false? (:store first-body)))
        (is (not (contains? first-body :max_output_tokens)))
        (is (= "namespace" (get-in first-body [:tools 0 :type])))
        (is (= ["user"] (mapv :role (:input first-body))))
        (is (= {:type "function_call_output" :call_id "abc" :output "found"}
               (last (:input second-body))))))))

(deftest stopped-streams
  (doseq [s ["data: [DONE]\n\n" (event {:type "response.incomplete"})
             (event {:type "response.function_call_arguments.delta" :delta "{"})]]
    (is (thrown? Exception (plan/consume (BufferedReader. (StringReader. s))))))
  (let [calls (atom 0)]
    (with-redefs [http/post (fn [& _] (swap! calls inc) {:status 429 :body (stream "{}")})
                  session/access! (constantly "fake")]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"settings/usage" (plan/complete {} [] [])))
      (is (= 1 @calls)))))

(deftest grant-and-refresh-contract
  (let [identity {:sub "alice" :iss oauth/issuer :email "alice@example.invalid"}
        tokens {:id_token "identity" :token_type "Bearer" :access_token "temporary"
                :refresh_token "replacement" :expires_in 3600}
        scopes "openid offline_access chatgpt.tokens.use.direct"]
    (with-redefs [oauth/verify-id! (fn [_ _ _] identity)]
      (let [disabled (#'oauth/session (assoc tokens :scope "openid") "issued" "nonce" nil)]
        (is (:disabled disabled))
        (is (= "issued" (:client disabled)))
        (is (nil? (:access disabled))))
      (is (thrown? Exception (#'oauth/session tokens "issued" "nonce" sample)))
      (with-redefs [http/post
                    (fn [url {:keys [form-params redirect-strategy]}]
                      (is (= "https://auth.openai.com/api/accounts/oauth/token" url))
                      (is (= :none redirect-strategy))
                      (is (= {:client_id "issued" :grant_type "refresh_token"
                              :refresh_token "old" :resource oauth/resource} form-params))
                      {:status 200 :body (json/write-str (dissoc tokens :id_token))})]
        (let [renewed (oauth/refresh! (assoc identity :client "issued" :refresh "old" :scope scopes))]
          (is (= "replacement" (:refresh renewed)))
          (is (= scopes (:scope renewed)))
          (is (= "alice" (:sub renewed))))))))

(deftest expired-session-recovery
  (isolated
   (fn []
     (with-redefs [oauth/login! (fn [_ _] sample)]
       (session/login! "personal"))
     (with-redefs [http/post (fn [& _] {:status 503 :body "{}"})]
       (is (thrown? Exception (session/access! "personal")))
       (is (= "personal" (session/selected))))
     (with-redefs [http/post (fn [& _] {:status 400 :body "{\"error\":\"invalid_grant\"}"})]
       (is (thrown? Exception (session/access! "personal")))
       (is (thrown? Exception (session/selected))))
     (let [stored (vault/transact! (fn [s] [s (get-in s [:accounts :personal])]))]
       (is (= "client-1" (:client stored)))
       (is (nil? (:refresh stored)))))))

(deftest callback-denial-and-client-mismatch
  (doseq [query ["error=access_denied" "code=good&client_id=wrong"]]
    (with-redefs-fn
      {#'oauth/open-browser!
       (fn [url]
         (let [{:strs [redirect_uri client_id state agent_name_hint]}
               (#'oauth/parse-query (.getRawQuery (URI. url)))]
           (is (= "saved" client_id))
           (is (nil? agent_name_hint))
           (http/get (str redirect_uri "?state=" state "&" query))))
       #'http/post (fn [& _] (throw (AssertionError. "Unexpected exchange")))}
      #(is (thrown? Exception (oauth/login! "host" {:client "saved"}))))))

(deftest distinct-callback-errors
  (doseq [[params message] [[nil #"No browser callback"]
                            [{"error" "access_denied"} #"access_denied"]
                            [{"error" "do-not-log"} #"sign-in error"]
                            [{"client_id" "issued"} #"missing its authorization code"]
                            [{"code" "do-not-log"} #"issued client ID"]]]
    (try
      (#'oauth/callback-form params nil "verifier" "redirect")
      (is false "Invalid callback accepted")
      (catch clojure.lang.ExceptionInfo e
        (is (re-find message (.getMessage e)))
        (is (not (str/includes? (.getMessage e) "do-not-log")))))))

(deftest fresh-authorization-after-invalid-grant
  (let [tabs (atom []) forms (atom [])
        open (fn [url]
               (let [params (#'oauth/parse-query (.getRawQuery (URI. url)))
                     n (count (swap! tabs conj params))]
                 (is (<= n 2))
                 (http/get (str (get params "redirect_uri") "?state=" (get params "state")
                                "&code=synthetic-" n (when (= n 1) "&client_id=issued")))))
        post (fn [_ opts]
               (let [n (count (swap! forms conj (:form-params opts)))]
                 (if (= n 1)
                   {:status 400 :body "{\"error\":\"invalid_grant\",\"error_description\":\"private\"}"}
                   {:status 200 :body (json/write-str {:id_token "identity" :token_type "Bearer"
                                                       :access_token "access" :refresh_token "refresh"
                                                       :scope "chatgpt.tokens.use.direct" :expires_in 3600})})))]
    (with-redefs-fn {#'oauth/open-browser! open #'http/post post
                     #'oauth/verify-id! (fn [_ _ nonce]
                                         (is (= (get (second @tabs) "nonce") nonce))
                                         {:sub "test"})}
      (fn []
        (let [printed (with-out-str (is (= "issued" (:client (oauth/login! "host" nil)))))]
          (is (str/includes? printed "invalid_grant"))
          (is (not (str/includes? printed "private"))))))
    (is (= [oauth/registration "issued"] (mapv #(get % "client_id") @tabs)))
    (is (= ["synthetic-1" "synthetic-2"] (mapv :code @forms)))
    (is (= 2 (count (distinct (map :code_verifier @forms)))))
    (doseq [[tab form] (map vector @tabs @forms)]
      (is (= "issued" (:client_id form)))
      (is (= (get tab "redirect_uri") (:redirect_uri form)))
      (is (= (get tab "code_challenge") (#'oauth/challenge (:code_verifier form)))))))

(deftest ignore-cookie-headers-on-token-requests
  (let [server (com.sun.net.httpserver.HttpServer/create (java.net.InetSocketAddress. "127.0.0.1" 0) 0)
        request (promise)
        body (.getBytes "{\"error\":\"invalid_grant\"}" "UTF-8")]
    (.createContext server "/api/accounts/oauth/token"
      (reify com.sun.net.httpserver.HttpHandler
        (handle [_ x]
          (with-open [exchange x]
            (deliver request (#'oauth/parse-query (slurp (.getRequestBody exchange))))
            (.add (.getResponseHeaders exchange) "Set-Cookie"
                  "synthetic=redacted; Expires=Wed, 23 Dec 2026 11:08:18 GMT; Secure; HttpOnly")
            (.sendResponseHeaders exchange 400 (alength body))
            (.write (.getResponseBody exchange) body)))))
    (.start server)
    (try
      (is (= :none (:cookie-policy oauth/options)))
      (is (false? (:decode-cookies oauth/options)))
      (with-redefs [oauth/issuer (str "http://127.0.0.1:" (.getPort (.getAddress server)))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"HTTP 400, invalid_grant"
                              (#'oauth/exchange {:code "test+/=" :client_id "issued"}))))
      (is (= {"code" "test+/=" "client_id" "issued" "resource" oauth/resource}
             (deref request 1000 nil)))
      (finally (.stop server 0)))))
