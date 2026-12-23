(ns ajent.responses
  "Translate between aJent's conversation format and OpenAI Responses.
   HTTP, retries, approval and execution stay in the shared runtime."
  (:require [clojure.string :as str]))

(defn- function-tool [{:keys [function]}]
  ;; mcp.clj wraps the function in a Chat Completions descriptor. Responses
  ;; expects the name and schema at the top level. MCP schemas may include
  ;; optional arguments, so opt out of automatic strict-schema conversion.
  (assoc (select-keys function [:name :description :parameters])
         :type "function" :strict false))

(defn- input-items [{:keys [role content tool_call_id] :as message}]
  ;; A single assistant turn can contain reasoning, text and several calls.
  ;; Preserve their original order. Metadata keeps these provider-specific
  ;; items out of the regular message JSON used by Chat Completions.
  (or (::output (meta message))
      (case role
        "tool" [{:type "function_call_output" :call_id tool_call_id :output content}]
        "assistant" (into (if (seq content) [{:role role :content content}] [])
                          (for [{:keys [id function]} (:tool_calls message)]
                            {:type "function_call" :call_id id
                             :name (:name function) :arguments (:arguments function)}))
        [(select-keys message [:role :content])])))

(defn payload [{:keys [model-name max-tokens reasoning-effort temperature]} messages tools]
  ;; Keep conversation state in the existing sliding window. With store=false
  ;; OpenAI returns opaque encrypted reasoning for replay between tool calls.
  ;; We never decode it, display it or require a server-side conversation ID.
  (when (some? temperature)
    (throw (IllegalArgumentException.
            "Use reasoning-effort instead of temperature for this Responses preset.")))
  (cond-> {:model model-name :store false
           :input (into [] (mapcat input-items) messages)}
    (seq tools) (assoc :tools (mapv function-tool tools))
    max-tokens (assoc :max_output_tokens max-tokens)
    reasoning-effort (assoc :reasoning {:effort reasoning-effort})))

(defn- tool-call [{:keys [call_id name arguments]}]
  ;; The output item ID identifies an API object. Only call_id correlates a
  ;; function request with its eventual MCP result, even with parallel calls.
  {:id call_id :type "function" :function {:name name :arguments arguments}})

(defn extract [{:keys [status output]}]
  ;; Never dispatch a partially generated action, even if its arguments
  ;; happen to be valid JSON when the output budget runs out.
  (when-not (and (= "completed" status) (vector? output)
                 (every? #(and (#{"reasoning" "message" "function_call"} (:type %))
                               (or (nil? (:status %)) (= "completed" (:status %)))) output))
    (throw (ex-info "Responses request incomplete, failed or unsupported. No tools executed."
                    {:status status})))
  (let [calls (mapv tool-call (filter #(= "function_call" (:type %)) output))
        text (->> output
                  (filter #(= "message" (:type %)))
                  (mapcat :content)
                  (keep #(case (:type %) "output_text" (:text %) "refusal" (:refusal %) nil))
                  (str/join "\n"))]
    (when (and (empty? calls) (str/blank? text))
      (throw (ex-info "Responses returned no text or function calls." {})))
    (cond-> {:content (not-empty text) :message-meta {::output output}}
      (seq calls) (assoc :tool-calls calls))))
