(ns ajent.chatgpt.oauth
  "Browser authorization for OpenAI's public, locally hosted clients."
  (:require [clj-http.client :as http]
            [clojure.data.json :as json]
            [clojure.string :as str])
  (:import [com.sun.net.httpserver HttpServer HttpHandler]
           [java.net URI InetSocketAddress URLDecoder URLEncoder]
           [java.security SecureRandom MessageDigest Signature KeyFactory]
           [java.security.spec RSAPublicKeySpec]
           [java.util Base64]))

(def issuer "https://auth.openai.com")
(def resource "https://api.openai.com/v1")
(def registration "dynamic_agent_client")
(defn now [] (quot (System/currentTimeMillis) 1000))
(defn- encode [bytes] (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) bytes))
(defn- decode [s] (.decode (Base64/getUrlDecoder) ^String s))
(defn- random-value [] (encode (.generateSeed (SecureRandom.) 32)))
(defn- challenge [^String verifier]
  (encode (.digest (MessageDigest/getInstance "SHA-256") (.getBytes verifier "US-ASCII"))))

(def options {:throw-exceptions false :redirect-strategy :none :retry-handler (constantly false)
              :connection-timeout 15000 :socket-timeout 30000 :as :text})

(defn- document [url]
  (let [r (http/get url options)]
    (when-not (= 200 (:status r)) (throw (ex-info "OpenAI identity metadata unavailable." {})))
    (json/read-str (:body r) :key-fn keyword)))

(defn- endpoint [key]
  (let [metadata (document (str issuer "/.well-known/openid-configuration"))
        url (key metadata)]
    (when-not (and (= issuer (:issuer metadata)) (string? url)
                   (str/starts-with? url (str issuer "/")))
      (throw (ex-info "Unexpected OpenAI discovery document." {})))
    url))

(defn- jwt-json [part] (json/read-str (String. ^bytes (decode part) "UTF-8") :key-fn keyword))

(defn verify-id!
  "Accept only RS256 from the issuer's discovered JWKS. Never fetch a URL
   supplied in a token header. Validate the claims before storing an account."
  [token client nonce]
  (try
    (let [[head body sig :as parts] (str/split token #"\." -1)
          {:keys [alg kid crit]} (jwt-json head)
          _ (when-not (and (= 3 (count parts)) (= "RS256" alg) (seq kid) (nil? crit))
              (throw (Exception.)))
          jwks (document (endpoint :jwks_uri))
          key (some #(when (and (= kid (:kid %)) (= "RSA" (:kty %))
                                (= "sig" (:use % "sig")) (= alg (:alg % alg))) %) (:keys jwks))
          integer #(BigInteger. 1 ^bytes (decode %))
          spec (RSAPublicKeySpec. (integer (:n key)) (integer (:e key)))
          public (.generatePublic (KeyFactory/getInstance "RSA") spec)
          verifier (doto (Signature/getInstance "SHA256withRSA")
                     (.initVerify public)
                     (.update (.getBytes (str head "." body) "US-ASCII")))]
      (when-not (.verify verifier ^bytes (decode sig)) (throw (Exception.)))
      (let [{:keys [iss aud exp sub azp nbf iat] :as claims} (jwt-json body)
            audiences (if (vector? aud) aud [aud])]
        (when-not (and (= issuer iss) (some #{client} audiences)
                       (if (or azp (> (count audiences) 1)) (= client azp) true)
                       (integer? exp) (> exp (now)) (<= (or nbf 0) (now))
                       (integer? iat) (<= iat (+ (now) 60))
                       (string? sub) (not (str/blank? sub))
                       (or (nil? nonce) (= nonce (:nonce claims))))
          (throw (Exception.)))
        (select-keys claims [:sub :email :iss])))
    (catch Exception _ (throw (ex-info "OpenAI ID token validation failed." {})))))

(defn- exchange [form]
  (let [r (http/post (str issuer "/api/accounts/oauth/token")
                     (assoc options :form-params (assoc form :resource resource)))
        data (try (json/read-str (:body r) :key-fn keyword) (catch Exception _ nil))]
    (when-not (and (= 200 (:status r)) data)
      (throw (ex-info "OpenAI token exchange failed."
                      {:expired (boolean (#{"invalid_grant" "invalid_refresh_token" "token_expired"
                                            "refresh_token_expired" "refresh_token_invalidated"
                                            "refresh_token_reused"} (:error data)))})))
    data))

(defn permitted? [scope]
  (boolean (some #{"chatgpt.tokens.use.direct"} (str/split (or scope "") #"\s+"))))

(defn- session [tokens client nonce previous]
  (let [{:keys [access_token refresh_token id_token expires_in scope token_type]} tokens
        claims (if (or nonce id_token) (verify-id! id_token client nonce) previous)
        grant (or scope (when-not nonce (:scope previous)))]
    (when (and previous (not= (:sub previous) (:sub claims)))
      (throw (ex-info "The selected registration belongs to another account." {})))
    (let [identity (assoc (select-keys claims [:sub :email :iss])
                          :client client :scope grant :id-token (or id_token (:id-token previous)))]
      ;; A person can sign in but decline plan usage. Remember the registration,
      ;; without enabling inference or substituting a billable API key.
      (if-not (permitted? grant)
        (assoc identity :disabled true)
        (do
          (when-not (and (= "bearer" (str/lower-case (or token_type "")))
                         (not (str/blank? access_token)) (not (str/blank? refresh_token))
                         (pos-int? expires_in))
            (throw (ex-info "Incomplete OpenAI access grant." {})))
          (assoc identity :access access_token :refresh refresh_token
                 :expires (+ (now) expires_in)))))))

(defn refresh! [{:keys [client refresh] :as previous}]
  (session (exchange {:client_id client :refresh_token refresh :grant_type "refresh_token"})
           client nil previous))

(defn revoke! [{:keys [client refresh]}]
  (let [url (endpoint :revocation_endpoint)
        request (assoc options :form-params {:client_id client :token refresh
                                             :token_type_hint "refresh_token"})]
    (loop [remaining 2]
      (let [status (try (:status (http/post url request)) (catch Exception _ 503))]
        (if (and (>= status 500) (pos? remaining))
          (do (Thread/sleep (* 500 (- 3 remaining))) (recur (dec remaining)))
          (= status 200))))))

(defn- parse-query [query]
  (let [unescape #(URLDecoder/decode ^String % "UTF-8")]
    (reduce (fn [m field]
              (let [[k v] (str/split field #"=" 2) k (unescape k)]
                (when (contains? m k) (throw (Exception.)))
                (assoc m k (unescape v))))
            {} (str/split query #"&"))))

(defn- callback [state result]
  (reify HttpHandler
    (handle [_ request]
      (with-open [x request]
        (let [uri (.getRequestURI x)
              params (try (parse-query (.getRawQuery uri)) (catch Exception _ nil))
              valid (and (= "GET" (.getRequestMethod x)) (= "/auth/callback" (.getPath uri))
                         (= state (get params "state"))
                         (or (get params "error") (seq (get params "code"))))
              data (.getBytes (if valid "Return to aJent to check sign-in." "Invalid callback.") "UTF-8")]
          (.set (.getResponseHeaders x) "Cache-Control" "no-store")
          (.sendResponseHeaders x (if valid 200 400) (alength data))
          (.write (.getResponseBody x) data)
          (when valid (deliver result params)))))))

(defn- open-browser! [url]
  (println "Continue with ChatGPT in your browser. Authorize plan usage to enable inference.")
  (try
    (cond
      (java.awt.Desktop/isDesktopSupported) (.browse (java.awt.Desktop/getDesktop) (URI. url))
      (= "Mac OS X" (System/getProperty "os.name")) (.start (ProcessBuilder. ["open" url]))
      :else (.start (ProcessBuilder. ["xdg-open" url])))
    (catch Exception _ (throw (ex-info "Cannot open the system browser. Run aJent on a desktop." {})))))

(defn- authorize [host client consent?]
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        redirect (str "http://127.0.0.1:" (.getPort (.getAddress server)) "/auth/callback")
        result (promise) state (random-value) nonce (random-value) verifier (random-value)
        params (cond-> {:client_id (or client registration) :ext_agent_host_id host
                        :redirect_uri redirect :response_type "code" :resource resource
                        :scope "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct"
                        :state state :nonce nonce :code_challenge_method "S256"
                        :code_challenge (challenge verifier)}
                 (nil? client) (assoc :agent_name_hint "aJent")
                 consent? (assoc :prompt "consent"))
        query (str/join "&" (for [[k v] params] (str (name k) "=" (URLEncoder/encode ^String v "UTF-8"))))]
    (try
      (.createContext server "/auth/callback" (callback state result))
      (.start server)
      (open-browser! (str issuer "/api/accounts/authorize?" query))
      (let [{:strs [code error client_id]} (deref result 180000 nil)
            issued (or client_id client)]
        (when (or error (str/blank? code) (str/blank? issued) (= registration issued)
                  (and client (not= issued client)))
          (throw (ex-info "Sign-in declined, incomplete or timed out." {})))
        [nonce {:client_id issued :grant_type "authorization_code" :code code
                :code_verifier verifier :redirect_uri redirect}])
      (finally (.stop server 0)))))

(defn login! [host previous]
  (loop [client (:client previous) retry? true]
    (let [[nonce form] (authorize host client (:disabled previous))
          tokens (try (exchange form)
                      (catch clojure.lang.ExceptionInfo e
                        (when-not (and retry? (:expired (ex-data e))) (throw e))))]
      (if tokens
        (session tokens (:client_id form) nonce previous)
        (recur (:client_id form) false)))))
