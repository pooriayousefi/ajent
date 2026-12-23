(ns ajent.responses-test
  (:require [ajent.agent :as agent]
            [ajent.cli :as cli]
            [ajent.llm :as llm]
            [ajent.responses :as responses]
            [ajent.tools :as tools]
            [clj-http.client :as http]
            [clojure.data.json :as json]
            [clojure.test :refer [deftest is]]))

(def astra ["--provider" "openai" "--model" "gpt-6.3-astra"])

(defn- answer [text]
  {:type "message" :role "assistant" :status "completed"
   :content [{:type "output_text" :text text :annotations []}]})

(defn- request-call [n]
  {:type "function_call" :id (str "fc_" n) :call_id (str "call_" n)
   :name "lookup" :arguments (json/write-str {:n n})})

(deftest responses-round-trip
  (let [schema {:name "lookup" :parameters {:type "object" :properties {}}}
        items [{:type "reasoning" :summary [] :encrypted_content "opaque"}
               (answer "Checking") (request-call 1) (request-call 2)]
        requests (atom [])
        post (fn [url {:keys [headers body]}]
               (is (= "https://api.openai.com/v1/responses" url))
               (is (= "Bearer dummy" (get headers "Authorization")))
               (let [n (count (swap! requests conj (json/read-str body :key-fn keyword)))]
                 {:status 200 :body (json/write-str
                                     {:status "completed"
                                      :output (if (= n 1) items [(answer "done")])})}))]
    (with-redefs-fn {#'cli/environment-value {"OPENAI_API_KEY" "dummy"}
                     #'http/post post
                     #'tools/get-tools (constantly [{:type "function" :function schema}])
                     #'tools/original-tool-name identity
                     #'tools/handle-tool-call (fn [tc] {:content (str "result-" (:id tc))})}
      (fn []
        (let [config (cli/parse-args astra)
              history (agent/run-agent config "system" [{:role "user" :content "query"}] 3)
              [first-body second-body] @requests]
          (is (= "responses" (:api config)))
          (is (= "done" (:content (last history))))
          (is (= 2 (count @requests)))
          (is (= [(assoc schema :type "function" :strict false)] (:tools first-body)))
          (is (= "gpt-6.3-astra" (:model first-body)))
          (is (= {:effort "medium"} (:reasoning first-body)))
          (is (false? (:store first-body)))
          (is (= 16384 (:max_output_tokens first-body)))
          (is (not-any? first-body [:temperature :max_tokens :messages :previous_response_id]))
          (is (= (into (:input first-body)
                       (concat items
                               [{:type "function_call_output" :call_id "call_1" :output "result-call_1"}
                                {:type "function_call_output" :call_id "call_2" :output "result-call_2"}]))
                 (:input second-body)))
          (is (not (.contains (json/write-str history) "opaque")))
          (is (thrown? IllegalArgumentException (cli/parse-args (into astra ["--temperature" "0.7"])))))))))

(deftest responses-without-tools
  (with-redefs [http/post (fn [_ {:keys [body]}]
                            (is (not (contains? (json/read-str body) "tools")))
                            {:status 200 :body (json/write-str
                                                {:status "completed"
                                                 :output [(answer "first") (answer "second")]})})]
    (is (= "first\nsecond" (:content (llm/chat-completion
                                      {:api "responses" :model-name "gpt-6.3-astra"} [] [])))))
  (is (= "declined" (:content (responses/extract
                                {:status "completed"
                                 :output [{:type "message" :content [{:type "refusal" :refusal "declined"}]}]})))))

(deftest incomplete-actions-never-run
  (doseq [response [{:status "incomplete" :output [(request-call 1)]}
                    {:status "failed" :output []}
                    {:status "completed" :output [(assoc (request-call 1) :status "incomplete")]}
                    {:status "completed" :output [{:type "shell_call"}]}
                    {:status "completed" :output []}]]
    (is (thrown? clojure.lang.ExceptionInfo (responses/extract response)))))
