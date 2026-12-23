(ns ajent.chat-completions
  "Wire format shared by llama.cpp and hosted Chat Completions providers."
  (:require [clojure.string :as str]))

;; Keep model-specific fields conditional. Sending OpenAI-only parameters
;; to every compatible server can cause a local request to fail validation.
(defn payload
  "Only includes optional sampling params when they are explicitly configured —
   strict online providers reject unknown fields like top_k, while local
   servers happily accept them."
  [{:keys [model-name temperature max-tokens top-p top-k seed response-format
            provider tool-reasoning-effort]}
   messages tools]
  (let [base-payload {:model       model-name
                      :messages    messages}]
    (cond-> base-payload
      (seq tools)     (assoc :tools tools)
      (some? temperature) (assoc :temperature temperature)
      (and (seq tools) tool-reasoning-effort) (assoc :reasoning_effort tool-reasoning-effort)
      max-tokens      (assoc (if (= "openai" provider) :max_completion_tokens :max_tokens)
                             max-tokens)
      top-p           (assoc :top_p top-p)
      top-k           (assoc :top_k top-k)
      seed            (assoc :seed seed)
      response-format (assoc :response_format response-format))))

(defn extract [parsed-response]
  (let [message     (get-in parsed-response [:choices 0 :message])
        reasoning   (get message :reasoning_content) ; Zhipu GLM-4.5+, DeepSeek-R1, local reasoning models
        content     (get message :content)
        tool-calls  (get message :tool_calls)]
    (when-not (and (or (nil? content) (string? content))
                   (or (nil? tool-calls) (vector? tool-calls))
                   (or (seq tool-calls) (not (str/blank? content))))
      (throw (ex-info "Provider returned no usable assistant message." {})))
    (cond-> {:content content :reasoning reasoning}
      (seq tool-calls) (assoc :tool-calls tool-calls))))
