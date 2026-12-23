(defproject org.clojars.pooriayousefi/ajent "2.6.0-SNAPSHOT"
  :description "Clojure agent runtime for local and hosted language models, named personas, and MCP tools"
  :url "https://github.com/pooriayousefi/ajent"
  :license {:name "Eclipse Public License 2.0"
            :url "https://www.eclipse.org/legal/epl-2.0/"}
  :dependencies [[org.clojure/clojure "1.12.6"]
                 [org.clojure/data.json "2.5.0"]
                 [clj-http "3.13.0"]
                 [org.clojars.pooriayousefi/mcp.clj "1.0.3"]]
  :main ajent.main
  :aot :all
  :uberjar-name "ajent.jar"
  :target-path "target"
  :scm {:name "git"
        :url "https://github.com/pooriayousefi/ajent"}
  :deploy-repositories [["clojars" {:url "https://clojars.org/repo"
                                    :username :env/CLOJARS_USERNAME
                                    :password :env/CLOJARS_PASSWORD
                                    :sign-releases false}]])

