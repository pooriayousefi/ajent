(ns ajent.chatgpt.plan
  "ChatGPT plan requests use a fixed endpoint and a separate authorization
   path. No API key or provider-file endpoint is consulted, even on failure."
  (:require [ajent.chatgpt.oauth :as oauth]
            [ajent.chatgpt.session :as session]
            [ajent.responses :as responses]
            [clj-http.client :as http]
            [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn- request [account]
  (assoc oauth/options :headers {"Authorization" (str "Bearer " (session/access! account))}))

(defn- failure! [status code & [request-id]]
  (let [limit? (or (= 429 status) (= "subscription_sharing_usage_limit_exceeded" code))]
    (throw (ex-info (cond
                      limit? (str "ChatGPT usage or rate limit reached. Manage usage at " session/usage-url)
                      (= 401 status) "ChatGPT authorization failed. Sign in again with ajent login."
                      (= 403 status) "ChatGPT plan, workspace or policy does not permit this request."
                      :else (str "ChatGPT request failed (HTTP " status ")."))
                    {:status status :request-id request-id :code code :stop-session (or limit? (#{401 403} status))}))))

(defn- admitted! [{:keys [status headers body]}]
  (when-not (= 200 status)
    (let [data (try (json/read-str (if (string? body) body (slurp body)) :key-fn keyword)
                    (catch Exception _ nil))]
      (failure! status (get-in data [:error :code]) (get headers "x-request-id")))))

(defn- send-request [send]
  ;; Only retry a 503 before a stream opens. Never replay a started response,
  ;; an allowance error or a rejected authorization.
  (loop [attempt 0]
    (let [{:keys [status body] :as result} (send)]
      (if (and (= status 503) (< attempt 2))
        (do (when (instance? java.io.Closeable body) (.close ^java.io.Closeable body))
            (Thread/sleep (* 500 (inc attempt)))
            (recur (inc attempt)))
        result))))

(defn models [account]
  (let [result (send-request #(http/get (str oauth/resource "/models") (request account)))
        body (:body result)]
    (admitted! result)
    (->> (:models (json/read-str body :key-fn keyword))
         (filter #(and (= "list" (:visibility %)) (not (str/blank? (:slug %)))))
         (mapv #(select-keys % [:slug :display_name])))))

(defn list-models! []
  (let [account (session/selected) catalog (models account)]
    (println "ChatGPT account" account)
    (when (empty? catalog) (println "No models available for this account."))
    (doseq [{:keys [slug display_name]} catalog] (println slug "-" display_name))))

(defn prepare [config]
  (let [account (session/selected)]
    (when-not (some #(= (:model-name config) (:slug %)) (models account))
      (throw (ex-info "Model unavailable for this account. Run ajent models." {})))
    (println "Using ChatGPT plan for" account "· Manage usage at" session/usage-url)
    (assoc config :account account)))

(defn payload [config messages tools]
  ;; Plan inference permits a smaller request shape than API-key billing.
  ;; Put our system prompt in instructions and group MCP functions in one
  ;; namespace. MCP execution remains local to the configured aJent runtime.
  (let [system? #(= "system" (:role %))
        prompt (str/join "\n" (map :content (filter system? messages)))
        base (responses/payload (select-keys config [:model-name]) (remove system? messages) tools)]
    (cond-> (assoc (dissoc base :tools) :stream true)
      (seq prompt) (assoc :instructions prompt)
      (seq tools) (assoc :tools [{:type "namespace" :name "ajent"
                                  :description "Functions from the user's configured MCP servers"
                                  :tools (:tools base)}]))))

(defn- read-event [^java.io.BufferedReader reader]
  ;; An SSE record can contain comments, event names and multiple data lines.
  ;; Only the blank line terminates an event. TCP packet boundaries do not.
  (loop [parts []]
    (when-let [line (.readLine reader)]
      (cond
        (empty? line) (if (seq parts) (str/join "\n" parts) (recur []))
        (str/starts-with? line "data:") (recur (conj parts (subs line 5)))
        :else (recur parts)))))

(defn consume [reader]
  (loop [printed? false]
    (let [data (read-event reader)]
      (when (or (nil? data) (= "[DONE]" (str/trim data)))
        (throw (ex-info "ChatGPT stream ended before completion. No new tools executed." {})))
      (let [{:keys [type delta response code]} (json/read-str data :key-fn keyword)]
        (case type
          ("response.output_text.delta" "response.refusal.delta")
          (do (print delta) (flush) (recur true))

          ;; Never execute streamed argument fragments. The completed response
          ;; is authoritative for every call, including parallel calls.
          "response.completed"
          (do
            (when printed? (println))
            (when (some #(and (= "function_call" (:type %))
                              (not= "ajent" (:namespace % "ajent"))) (:output response))
              (throw (ex-info "Unexpected tool namespace." {})))
            (assoc (responses/extract response) :streamed? printed?))

          ("response.failed" "response.incomplete" "error")
          (failure! 200 (or code (get-in response [:error :code])))

          (recur printed?))))))

(defn complete [config messages tools]
  (let [options (-> (request (:account config))
                    (assoc :as :stream :socket-timeout 300000 :content-type :json
                           :accept "text/event-stream"
                           :body (json/write-str (payload config messages tools))))
        result (send-request #(http/post (str oauth/resource "/responses") options))]
    (with-open [body (:body result)]
      (admitted! result)
      (consume (io/reader body :encoding "UTF-8")))))
