(ns ajent.cli
  "Command-line entrance: argument parsing, banner, usage, startup summary."
  (:require [ajent.providers :as providers]
            [clojure.string  :as str])
  (:import [java.net URI URISyntaxException]))

(def ^:const version "2.6.0-SNAPSHOT")

(def ^:private help-flags    #{"help" "--help" "-h"})
(def ^:private version-flags #{"-v" "--version"})

(defn help-requested?    [args] (or (empty? args) (contains? help-flags    (first args))))
(defn version-requested? [args] (contains? version-flags (first args)))

;; ---------------------------------------------------------------------------
;; Output: banner, usage, summary
;; ---------------------------------------------------------------------------

(defn print-banner []
  (println
   (str
    "\n"
    "  ──────────────────────────────────────────────────────────\n"
    "   aJent v" version "  ·  Agentic AI Framework\n"
    "   offline & online LLM providers  ·  concurrent MCP tool fleet\n"
    "  ──────────────────────────────────────────────────────────\n")))

(defn print-usage []
  (println
   (str
    "aJent v" version " — agentic AI framework (offline + online LLM providers)\n\n"
    "Usage:\n"
    "  ajent login [NAME] | accounts | models | usage | logout [NAME]\n"
    "  ajent --provider chatgpt --model SLUG [--no-tools]\n"
    "  java -jar ajent.jar [--agent NAME] --provider NAME --model NAME [--temperature N]\n"
    "  java -jar ajent.jar local HOST [MODEL [TEMP]]\n"
    "  java -jar ajent.jar online PROVIDER [MODEL [TEMP]]\n\n"
    "  --agent NAME     Prompt in cfg/system_prompts.json (default: orchestrator)\n"
    "  --provider NAME  chatgpt or a configured provider (required)\n"
    "  --model NAME     Configured model or slug from ajent models (required)\n"
    "  --temperature N  Override model temperature\n"
    "  --no-tools      Skip MCP discovery and tool execution\n"
    "  --workspace DIR Default directory for file tools (sent to the model)\n"
    "  --help           Show this help\n\n"
    "Development: lein run --provider local --model gpt-oss-20b\n\n"
    "Configured providers and models:\n" (providers/provider-table))))

(defn- row [label value]
  (format "  %-13s %s" label value))

(defn print-startup-summary
  "Prints the resolved runtime configuration."
  [config]
  (let [{:keys [agent config-path provider base-url model-name temperature api-key
                max-iterations history-window]} config]
    (println
     (str
      "\n"
      (row "Agent"       (or agent "orchestrator"))
      "\n" (row "Provider"    provider)
      (when config-path (str "\n" (row "Provider file" config-path)))
      "\n" (row "Mode" (some-> (:mode config) name))
      "\n" (row "Tools" (if (:no-tools config) "disabled" "MCP"))
      "\n" (row "Endpoint"    base-url)
      "\n" (row "API"         (or (:api config) "chat-completions"))
      "\n" (row "Model"       model-name)
      "\n" (row "Temperature" (or temperature "provider default"))
      "\n" (row "API Key"     (if (str/blank? api-key) "none" "configured"))
      "\n" (row "Iterations"  (str max-iterations " / turn"))
      "\n" (row "History"     (str history-window " messages"))
      "\n"))))

;; ---------------------------------------------------------------------------
;; Argument parsing
;; ---------------------------------------------------------------------------

(defn- fail! [msg]
  (throw (IllegalArgumentException. msg)))

(defn- clean-url [u]
  (let [s (str/trim (str u))]
    (if (str/ends-with? s "/")
      (clean-url (subs s 0 (dec (count s))))
      s)))

(defn- endpoint-url? [^String value]
  (try
    (let [uri (URI. value)]
      (and (contains? #{"http" "https"} (.getScheme uri))
           (.getHost uri)
           (nil? (.getUserInfo uri))
           (nil? (.getRawQuery uri))
           (nil? (.getRawFragment uri))
           (or (= -1 (.getPort uri)) (<= 1 (.getPort uri) 65535))))
    (catch URISyntaxException _ false)))

(defn- environment-value [variable]
  (when variable
    (let [value (System/getenv variable)]
      (when-not (str/blank? value) value))))

(defn- resolve-common-config [provider-id settings model-name temp-str]
  (let [{:keys [mode api-key-env default-model default-temp temp]} settings
        model (or (not-empty model-name) default-model)
        url (clean-url (:base-url settings))
        temperature (if temp-str (parse-double temp-str) (or default-temp temp (when-not (= provider-id "openai") 0.7)))
        online? (= :online mode)
        key (or (environment-value api-key-env)
                (when online? (environment-value "AJENT_API_KEY")))]
    (when-not (#{:local :online} mode)
      (fail! (str "Invalid mode for provider '" provider-id "'.")))
    (when (str/blank? model)
      (fail! (str "No default model for '" provider-id "'. Specify a model.")))
    (when-not (endpoint-url? url)
      (fail! (str "Provider '" provider-id "' requires an absolute HTTP(S) base-url.")))
    (when (and online? (not (str/starts-with? url "https://")))
      (fail! "Online providers require HTTPS."))
    (doseq [k [:max-iterations :max-observation-chars :history-window :max-attempts
               :max-parallel-tools :timeout :max-tokens]
            :when (contains? settings k)]
      (when-not (and (pos-int? (get settings k)) (<= (get settings k) Integer/MAX_VALUE))
        (fail! (str (name k) " must be a positive integer."))))
    (when-not (or (and (nil? temperature) (nil? temp-str))
                  (and (number? temperature) (Double/isFinite (double temperature))))
      (fail! "Temperature must be a finite number."))
    (when (and (= "responses" (:api settings)) (some? temperature))
      (fail! "Use reasoning-effort instead of --temperature for this Responses preset."))
    (when (and (or online? api-key-env) (nil? key))
      (fail! (str "Missing API key. Set " (or api-key-env "AJENT_API_KEY")
                  (when (and online? api-key-env) " or AJENT_API_KEY") ".")))
    (merge {:agent "orchestrator" :max-iterations 20 :history-window 20
            :max-observation-chars 4000 :max-attempts 3}
           (dissoc settings :models)
           {:provider provider-id :base-url url :model-name model
            :temperature temperature :api-key key})))

(defn- parse-local-args [[host model temp]]
  (let [settings (assoc (providers/resolve-provider "local")
                        :mode :local :api-key-env nil
                        :base-url (providers/host->base-url host))]
    (resolve-common-config "local" settings model temp)))

(defn- parse-online-args [[id model temp]]
  (let [provider (or (providers/resolve-provider id model)
                     (fail! (str "Unknown online provider '" id "'.")))
        mode (or (some-> (:mode provider) keyword)
                 (when (:api-key-env provider) :online))]
    (when-not (= mode :online)
      (fail! (str "'" id "' is not configured as an online provider.")))
    (resolve-common-config id (assoc provider :mode mode) model temp)))

(defn- parse-configured-args [args]
  (let [options (loop [[flag & more] args parsed {}]
                  (cond
                    (nil? flag) parsed
                    (contains? parsed flag) (fail! (str "Duplicate option: " flag))
                    (= "--no-tools" flag) (recur more (assoc parsed flag true))
                    (#{"--agent" "--provider" "--model" "--temperature" "--workspace"} flag)
                    (let [[value & tail] more]
                      (when (or (str/blank? value) (str/starts-with? value "--"))
                        (fail! (str flag " requires a value.")))
                      (recur tail (assoc parsed flag value)))
                    :else (fail! (str "Unknown option: " flag))))
        {agent-name "--agent" provider-name "--provider" model-name "--model"
         :or {agent-name "orchestrator"}} options
        path providers/path]
    (when (or (nil? provider-name) (nil? model-name))
      (fail! "Both --provider and --model are required."))
    ;; The chatgpt route is account-scoped and cannot inherit AJENT_API_KEY
    ;; or endpoint overrides from a local configuration file.
    (if (= "chatgpt" provider-name)
      (do
        (when (contains? options "--temperature")
          (fail! "ChatGPT plan requests do not accept --temperature."))
        {:provider "chatgpt" :mode :online :api "chatgpt-plan"
         :base-url "https://api.openai.com/v1" :model-name model-name
         :agent agent-name :workspace (get options "--workspace")
         :no-tools (boolean (get options "--no-tools"))
         :max-iterations 20 :history-window 20})
      (let [provider (get (providers/configured-providers) provider-name)
            model (providers/model-settings provider model-name)]
        (when-not provider
          (fail! (str "Unknown provider '" provider-name "' in " path)))
        (when-not model
          (fail! (str "Unknown model '" model-name "' for provider '" provider-name "'.")))
        (resolve-common-config provider-name
                               (assoc (merge provider model)
                                      :agent agent-name :config-path path
                                      :workspace (get options "--workspace")
                                      :no-tools (boolean (get options "--no-tools")))
                               model-name (get options "--temperature"))))))

(defn parse-args [args]
  (let [[mode & more] args]
    (when (and (#{"local" "online"} mode) (> (count more) 3))
      (fail! "Too many positional arguments. Use --provider and --model for named options."))
    (case mode
      "local" (parse-local-args more)
      "online" (parse-online-args more)
      (parse-configured-args args))))

