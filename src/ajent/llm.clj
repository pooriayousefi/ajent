(ns ajent.llm
  (:require [ajent.chat-completions :as chat]
            [ajent.responses :as responses]
            [clj-http.client :as client]
            [clojure.data.json :as json]
            [clojure.string :as str]))

(defn build-message [role prompt]
  {:role role
   :content prompt})

;; ---------------------------------------------------------------------------
;; Internal helpers
;; ---------------------------------------------------------------------------

(defn- body->str [body]
  (cond
    (nil? body)                                   ""
    (string? body)                                body
    (instance? java.io.InputStream body)          (slurp body)
    (bytes? body)                                 (String. ^bytes body "UTF-8")
    :else                                         (str body)))

(defn- ensure-success! [{:keys [status]}]
  (when-not (<= 200 status 299)
    (throw (ex-info (str "LLM provider returned HTTP " status) {:status status}))))

(def ^:private retryable-statuses #{429 500 502 503 504 529})

(defn- backoff-ms [attempt]
  (* 5000 attempt)) ; 5s, 10s, 15s…

;; ---------------------------------------------------------------------------
;; Public API
;; ---------------------------------------------------------------------------

(defn chat-completion
  "Shared entry point for Chat Completions and Responses —
   local servers (llama.cpp, vLLM, Ollama, LM Studio) or online providers.
   Sends a Bearer token only when an API key is configured, and retries
   transient failures (429/5xx) with linear backoff."
  [config messages tools]
  (let [{:keys [base-url api-key timeout max-attempts]
         :or {timeout 120000 max-attempts 3}} config
        ;; Select a wire protocol per model, since a single provider can use
        ;; both APIs. Never retry a failed request on a different endpoint.
        [path encode decode] (case (:api config)
                               "responses" ["/responses" responses/payload responses/extract]
                               (nil "chat-completions") ["/chat/completions" chat/payload chat/extract]
                               (throw (IllegalArgumentException. "Unknown provider API.")))
        endpoint (str base-url path)
        payload  (encode config messages tools)
        headers  (cond-> {"Content-Type" "application/json"}
                   (not (str/blank? api-key))
                   (assoc "Authorization" (str "Bearer " api-key)))
        request  {:headers            headers
                  :body               (json/write-str payload)
                  :as                 :text
                  :throw-exceptions   false
                  :connection-timeout timeout
                  :socket-timeout     timeout
                  :redirect-strategy  :none
                  :retry-handler      (constantly false)}]
    (loop [attempt 1]
      (let [resp   (client/post endpoint request)
            status (:status resp)]
        (if (and (contains? retryable-statuses status) (< attempt max-attempts))
          (do
            (println (str "\n⏳ Provider returned HTTP " status " — retrying in "
                          (/ (backoff-ms attempt) 1000) "s (attempt "
                          (inc attempt) " of " max-attempts ")…"))
            (Thread/sleep (backoff-ms attempt))
            (recur (inc attempt)))
          (do
            (ensure-success! resp)
            (decode
             (try
               (json/read-str (body->str (:body resp)) :key-fn keyword)
               (catch Exception _
                 (throw (ex-info "Provider returned invalid JSON." {})))))))))))
