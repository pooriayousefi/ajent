(ns ajent.providers-test
  (:require [ajent.agent :as agent]
            [ajent.cli :as cli]
            [ajent.providers :as providers]
            [ajent.tools :as tools]
            [clojure.data.json :as json]
            [clojure.test :refer [deftest is]])
  (:import [com.sun.net.httpserver HttpServer HttpHandler]
           [java.net InetSocketAddress]))

(deftest shared-catalog
  (with-redefs-fn {#'providers/legacy-overrides (constantly nil)
                    #'ajent.cli/environment-value {"GROQ_API_KEY" "example"
                                                  "AJENT_API_KEY" "fallback"}}
    (fn []
      (let [legacy (cli/parse-args ["online" "groq"])
            current (cli/parse-args ["--provider" "groq" "--model" (:model-name legacy)])]
        (is (= "example" (:api-key current) (:api-key legacy)))
        (is (= (:base-url legacy) (:base-url current))))
      (is (= "fallback" (:api-key (cli/parse-args ["online" "zai"]))))
      (is (nil? (:api-key (cli/parse-args ["local" "http://localhost:8080"]))))
      (is (thrown? IllegalArgumentException (cli/parse-args ["online" "ollama"])))
      (is (thrown? IllegalArgumentException (cli/parse-args ["online" "groq" "x" "NaN"])))))
  (with-redefs-fn {#'ajent.cli/environment-value (constantly nil)}
    #(is (thrown-with-msg? IllegalArgumentException #"GROQ_API_KEY"
                           (cli/parse-args ["--provider" "groq" "--model" "openai/gpt-oss-120b"])))))

(deftest local-and-hosted-chat
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        url (str "http://127.0.0.1:" (.getPort (.getAddress server)) "/v1")
        requests (atom [])
        response (.getBytes (json/write-str {:choices [{:message {:content "hello"}}]}) "UTF-8")]
    (.createContext server "/v1/chat/completions"
      (reify HttpHandler
        (handle [_ exchange]
          (with-open [e exchange]
            (swap! requests conj [(.getFirst (.getRequestHeaders e) "Authorization")
                                  (json/read-str (slurp (.getRequestBody e)) :key-fn keyword)])
            (.sendResponseHeaders e 200 (alength response))
            (.write (.getResponseBody e) response)))))
    (.start server)
    (try
      (with-redefs-fn {#'ajent.cli/environment-value {"AJENT_API_KEY" "fallback"
                                                     "OPENAI_API_KEY" "dummy"}
                       #'tools/get-tools (constantly [])}
        (fn []
          (doseq [[id model] [["local" "gpt-oss-20b"] ["openai" "gpt-6-luna"]]]
            (let [settings (cli/parse-args ["--provider" id "--model" model "--temperature" "0"])
                  history (agent/run-agent (assoc settings :base-url url)
                                           "test" [{:role "user" :content "hi"}] 1)]
              (is (= "hello" (:content (last history))))))))
      (is (= [nil "Bearer dummy"] (mapv first @requests)))
      (is (= ["gpt-oss-20b" "gpt-6-luna"] (mapv #(get-in % [1 :model]) @requests)))
      (is (every? #(zero? (get-in % [1 :temperature])) @requests))
      (finally (.stop server 0)))))
