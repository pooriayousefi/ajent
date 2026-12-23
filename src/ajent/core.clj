(ns ajent.core
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [ajent.agent :as agent]
            [ajent.chatgpt.plan :as plan]
            [ajent.chatgpt.session :as session]
            [ajent.chatgpt.vault :as vault]
            [ajent.cli   :as cli]
            [ajent.config :as config]
            [ajent.tools :as tools]))

(defn build-system-prompt [agent-name]
  (let [path "cfg/system_prompts.json"
        prompt (get (config/read-json path) (keyword agent-name))]
    (when-not (and (string? prompt) (not (str/blank? prompt)))
      (throw (IllegalArgumentException.
              (str "Unknown or empty agent prompt '" agent-name "' in " path))))
    (println "System prompts:" path)
    prompt))

(defn- session-prompt [{:keys [agent workspace no-tools]}]
  (let [prompt (build-system-prompt (or agent "orchestrator"))]
    (cond
      no-tools (str prompt "\nNo tools are available. Do not claim to have executed actions.")
      workspace
      (let [dir (.getCanonicalFile (io/file workspace))]
        (java.nio.file.Files/createDirectories (.toPath dir)
                                               (make-array java.nio.file.attribute.FileAttribute 0))
        (str prompt "\nUse absolute paths for file and document operations."
             " Resolve relative filenames under this default workspace: " (.getPath dir)))
      :else prompt)))

(defn- apply-sliding-window
  "Keeps the most recent N messages without splitting assistant tool calls from their responses."
  [messages window-size]
  (if (<= (count messages) window-size)
    messages
    (loop [msgs (subvec (vec messages) (- (count messages) window-size))]
      (let [first-msg (first msgs)]
        (cond
          (nil? first-msg) []
          (= (:role first-msg) "tool") (recur (vec (rest msgs)))
          (and (= (:role first-msg) "assistant") (:tool_calls first-msg))
          (recur (vec (drop-while #(= (:role %) "tool") (rest msgs))))
          :else (vec msgs))))))

(defn- chat-loop [config system-prompt]
  (loop [history []]
    (print "\naJent> ")
    (flush)
    (let [input (read-line)]
      (if (or (nil? input) (contains? #{"exit" "quit"} input))
        (println "Goodbye!")
        (let [new-history (conj history {:role "user" :content input})
              final-messages (try
                               (agent/run-agent config system-prompt new-history
                                                (:max-iterations config))
                               (catch Exception e
                                 (when (:stop-session (ex-data e)) (throw e))
                                 (println (str "\nTurn stopped: "
                                               (.getMessage e)))
                                 nil))]
          (if final-messages
            (let [clean (filterv #(not= (:role %) "system") final-messages)
                  window (apply-sliding-window clean (:history-window config))]
              (recur window))
            (recur history)))))))

(defn- start-chat [config]
  (let [prompt (session-prompt config)]
    (cli/print-banner)
    (cli/print-startup-summary config)
    (try
      (when-not (:no-tools config)
        (binding [tools/*provider-key-env* (:api-key-env config)]
          (tools/get-tools)))
      (println "\n  Ready. Type 'exit' or 'quit' to stop.")
      (chat-loop config prompt)
      (finally
        (when-not (:no-tools config) (tools/close-connections!))))))

(defn run [& args]
  (cond
    (cli/version-requested? args) (println (str "aJent " cli/version))
    (cli/help-requested? args) (cli/print-usage)
    (= ["usage"] (vec args)) (println "Manage ChatGPT plan usage at" session/usage-url)
    (= ["models"] (vec args)) (vault/with-password plan/list-models!)
    (#{"login" "logout" "accounts"} (first args))
    (vault/with-password #(session/command! args))
    :else
    (let [config (cli/parse-args args)]
      (if (= "chatgpt-plan" (:api config))
        (vault/with-password #(start-chat (plan/prepare config)))
        (start-chat config)))))
