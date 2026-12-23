(ns ajent.runtime-test
  (:require [ajent.agent :as agent]
            [ajent.cli :as cli]
            [ajent.core :as core]
            [ajent.llm :as llm]
            [ajent.tools :as tools]
            [clj-http.client :as http]
            [clojure.data.json :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(def zhipu ["--provider" "zhipu" "--model" "glm-4-plus"])

(deftest uploaded-provider
  (with-redefs-fn {#'cli/environment-value {"ZHIPU_API_KEY" "dummy"}}
    (fn []
      (let [settings (cli/parse-args (into ["--no-tools"] zhipu))]
        (is (= "https://open.bigmodel.cn/api/paas/v4" (:base-url settings)))
        (is (= "dummy" (:api-key settings)))
        (is (= 4096 (:max-tokens settings)))
        (is (= 40 (:max-iterations settings)))
        (is (:no-tools settings)))
      (is (thrown? IllegalArgumentException (cli/parse-args (into zhipu zhipu)))))))

(deftest workspace-prompt
  (let [root (.toFile (java.nio.file.Files/createTempDirectory
                       "ajent" (make-array java.nio.file.attribute.FileAttribute 0)))
        dir (java.io.File. root "work")
        opts {:workspace (.getPath dir)}]
    (try
      (is (not (str/includes? (#'core/session-prompt (assoc opts :no-tools true)) (.getPath dir))))
      (is (not (.exists dir)))
      (is (str/includes? (#'core/session-prompt opts) (.getCanonicalPath dir)))
      (is (.isDirectory dir))
      (finally (.delete dir) (.delete root)))))

(defn- call [id tool args]
  {:id id :type "function" :function {:name tool :arguments args}})

(deftest no-tools-is-enforced
  (with-redefs [tools/get-tools (fn [] (throw (AssertionError. "MCP started")))
                llm/chat-completion (fn [_ _ schemas]
                                      (is (empty? schemas))
                                      {:tool-calls [(call "1" "run_command" "{}")]})]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"none are enabled"
                          (agent/run-agent {:no-tools true} "test" [] 1)))))

(deftest ordered-dispatch
  (let [calls [(call "1" "lookup" "{}") (call "2" "lookup" "[]")
               (call "3" "run_command" "{\"command\":\"pwd\"}") (call "4" "lookup" "{}")]
        executed (atom #{})]
    (with-redefs [tools/get-tools (constantly [{:type "function"}])
                  tools/original-tool-name identity
                  tools/handle-tool-call (fn [tc]
                                           (swap! executed conj (:id tc))
                                           {:content "result"})
                  llm/chat-completion (fn [_ history _]
                                        (if (= "tool" (:role (last history)))
                                          {:content "finished"}
                                          {:tool-calls calls}))]
      (let [history (with-in-str "n\n" (agent/run-agent {:max-parallel-tools 2} "test" [] 2))
            results (filterv #(= "tool" (:role %)) history)]
        (is (= #{"1" "4"} @executed))
        (is (= ["1" "2" "3" "4"] (mapv :tool_call_id results)))
        (is (str/includes? (:content (results 1)) "Invalid arguments"))
        (is (str/includes? (:content (results 2)) "denied"))
        (is (= "finished" (:content (last history)))))
      (is (thrown? clojure.lang.ExceptionInfo
                   (#'agent/validate-calls! [(first calls) (first calls)]))))))

(deftest transient-failures-and-invalid-responses
  (let [attempt (atom 0)
        config {:base-url "https://example.invalid" :model-name "test" :max-attempts 2}]
    (with-redefs-fn {#'llm/backoff-ms (constantly 0)
                     #'http/post (fn [_ opts]
                                   (is (= :none (:redirect-strategy opts)))
                                   (if (= 1 (swap! attempt inc))
                                     {:status 429}
                                     {:status 200 :body (json/write-str
                                                         {:choices [{:message {:content "ok"
                                                                               :tool_calls []}}]})}))}
      #(is (= {:content "ok" :reasoning nil} (llm/chat-completion config [] []))))
    (is (= 2 @attempt))
    (doseq [[status body] [[401 "private"] [307 "private"] [200 "{}"] [200 "invalid"]]]
      (with-redefs [http/post (constantly {:status status :body body})]
        (try
          (llm/chat-completion config [] [])
          (is false "Expected a provider exception")
          (catch clojure.lang.ExceptionInfo e
            (is (not (str/includes? (str (.getMessage e) (ex-data e)) "private")))))))))

(deftest openai-request-contract
  (with-redefs-fn {#'cli/environment-value {"OPENAI_API_KEY" "dummy"}
                    #'http/post
                    (fn [url {:keys [headers body]}]
                      (is (= "https://api.openai.com/v1/chat/completions" url))
                      (is (= "Bearer dummy" (get headers "Authorization")))
                      (let [payload (json/read-str body :key-fn keyword)]
                        (is (= 4096 (:max_completion_tokens payload)))
                        (is (not (contains? payload :max_tokens)))
                        (is (not (contains? payload :temperature)))
                        (is (= (when (seq (:tools payload)) "none") (:reasoning_effort payload))))
                      {:status 200 :body (json/write-str {:choices [{:message {:content "OK"}}]})})}
    (fn []
      (let [config (cli/parse-args ["--provider" "openai" "--model" "gpt-6-luna"])]
        (doseq [schemas [[] [{:type "function" :function {:name "ping"}}]]]
          (is (= "OK" (:content (llm/chat-completion config [] schemas)))))))))
