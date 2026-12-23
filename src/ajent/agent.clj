(ns ajent.agent
  (:require [ajent.chatgpt.plan :as plan]
            [ajent.llm   :as llm]
            [ajent.tools :as tools]
            [clojure.data.json :as json]
            [clojure.string    :as str]))

(defn- print-status [message]
  (println (str "\n" message))
  (flush))

(defn- truncate-observation
  "Truncates massive tool outputs so they don't blow up the LLM context."
  [content max-chars]
  (if (and max-chars (> (count content) max-chars))
    (str (subs content 0 max-chars) "\n... [TRUNCATED to " max-chars " chars]")
    content))

(defn- parse-tool-arguments [tool-call]
  (let [raw (get-in tool-call [:function :arguments])
        args (if (string? raw) (json/read-str raw :key-fn keyword) raw)]
    (when-not (map? args)
      (throw (ex-info "Tool arguments must be a JSON object." {})))
    args))

(defn- confirm-destructive-action [tool-name args-map]
  (let [is-destructive (#{"delete_file" "delete_directory" "run_command"} tool-name)]
    (if is-destructive
      (do
        (println "\n🚨 SECURITY GATE: Shell or deletion request.")
        (println (str "   Tool: " tool-name))
        (println (str "   Target: " (if (= tool-name "run_command")
                                      (:command args-map)
                                      (:path args-map "unknown path"))))
        (print "   Approve this action? [y/N]: ")
        (flush)
        (let [response (read-line)]
          (boolean (and response (or (= response "y") (= response "Y"))))))
      true)))

(defn- check-call [tc]
  (if-let [tool-name (tools/original-tool-name (get-in tc [:function :name]))]
    (if-let [args (try (parse-tool-arguments tc) (catch Exception _ nil))]
      (when-not (confirm-destructive-action tool-name args)
        "User denied the action.")
      "Invalid arguments. Supply a JSON object.")
    "Unknown tool."))

(defn- execute-call [tc error limit]
  (let [content (if error
                  (str "Error: " error)
                  (try
                    (str (:content (tools/handle-tool-call tc)))
                    (catch Exception _ "MCP tool call failed.")))]
    (print-status (str (if error "Skipped " "Observation received from ") (get-in tc [:function :name])))
    {:role "tool" :tool_call_id (:id tc)
     :content (truncate-observation content limit)}))

(defn- dispatch [config calls]
  ;; Read approvals on the console thread before starting any work.
  (let [checked (mapv (fn [tc] [tc (check-call tc)]) calls)
        limit (:max-observation-chars config 4000)
        width (min 32 (:max-parallel-tools config 8))]
    (print-status (str "Action... " (count (remove second checked)) " approved tool call(s)."))
    (reduce (fn [results batch]
              (let [jobs (mapv (fn [[tc error]] (future (execute-call tc error limit))) batch)]
                (into results (map deref) jobs)))
            [] (partition-all width checked))))

(defn- validate-calls! [calls]
  (let [valid? #(and (string? %) (not (str/blank? %)))]
    (when-not (and (every? #(and (valid? (:id %))
                                  (valid? (get-in % [:function :name]))) calls)
                   (= (count (set (map :id calls))) (count calls)))
      (throw (ex-info "Invalid or duplicate tool call identifiers. No calls executed." {})))))

(defn run-agent
  "Run a single turn. Batch independent MCP calls and preserve response order."
  [config system-prompt messages max-iterations]
  (let [complete (if (= "chatgpt-plan" (:api config)) plan/complete llm/chat-completion)
        schemas (if (:no-tools config) [] (tools/get-tools))]
    (loop [history (into [{:role "system" :content system-prompt}] messages)
           remaining max-iterations]
      (if-not (pos? remaining)
        (do (print-status "Turn stopped at the iteration limit.") history)
        (do
          (print-status "Reasoning... waiting for the model.")
          (let [{:keys [content tool-calls message-meta streamed?]} (complete config history schemas)
                ;; Store the provider's replay data on the message itself so
                ;; trimming history also releases its associated API items.
                assistant (cond-> (with-meta {:role "assistant" :content content} message-meta)
                            (seq tool-calls) (assoc :tool_calls tool-calls))]
            (when-not (or streamed? (str/blank? content)) (println content))
            (if (seq tool-calls)
              (do
                (when (empty? schemas)
                  (throw (ex-info "Model requested tools but none are enabled." {})))
                (validate-calls! tool-calls)
                (let [responses (dispatch config tool-calls)]
                  (recur (into (conj history assistant) responses) (dec remaining))))
              (conj history assistant))))))))
