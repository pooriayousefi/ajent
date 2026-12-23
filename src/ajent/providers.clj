(ns ajent.providers
  "Shared provider catalog for configured and positional launches."
  (:require [ajent.config :as config]
            [clojure.string :as str])
  (:import [java.io File]))

(def path "cfg/ai_providers.json")

(defn- provider-mode [{:keys [mode models api-key-env]}]
  (cond
    mode (keyword mode)
    (or api-key-env (some :api-key-env models)) :online
    :else :local))

(defn configured-providers []
  (let [entries (:providers (config/read-json path))
        valid-names? (fn [xs k]
                       (and (vector? xs) (seq xs)
                            (every? #(and (string? (k %)) (not (str/blank? (k %)))) xs)
                            (apply distinct? (map k xs))))]
    (when-not (valid-names? entries :name)
      (throw (IllegalArgumentException. "Expected a nonempty array of uniquely named providers.")))
    (into {} (for [{:keys [name models] :as p} entries]
               (do
                 (when-not (valid-names? models :model-name)
                   (throw (IllegalArgumentException. (str "Invalid or duplicate models for " name))))
                 [name (assoc p :mode (provider-mode p))])))))

(defn model-settings [provider model-name]
  (some #(when (= model-name (:model-name %)) %) (:models provider)))

(defn- positional-defaults [p model-name]
  (let [default (or (:default-model p) (:model-name (first (:models p))))
        model (or (model-settings p model-name)
                  (model-settings p default)
                  (first (:models p)))
        online? (= :online (:mode p))]
    (merge {:max-iterations (if online? 40 15)
            :history-window (if online? 60 20)
            :default-model default}
           p (when-not (= "local" (:name p)) model))))

(defn- legacy-overrides []
  (let [file (File. "providers.json")]
    (when (.exists file)
      (into {} (for [[id p] (config/read-json file)]
                 [(name id) p])))))

(defn known-providers []
  (merge-with merge (update-vals (configured-providers) #(positional-defaults % nil))
              (legacy-overrides)))

(defn resolve-provider
  ([id] (resolve-provider id nil))
  ([id model-name]
   (merge (some-> (get (configured-providers) id) (positional-defaults model-name))
          (get (legacy-overrides) id))))

(defn host->base-url
  "Converts a bare host URL into an OpenAI-compatible base URL.
   Appends /v1 unless the URL already ends in a version segment (/v1, /v4…)."
  [host]
  (let [u (str/trim (str host))]
    (cond
      (str/blank? u)         nil
      (str/ends-with? u "/") (host->base-url (subs u 0 (dec (count u))))
      (re-find #"/v\d+$" u)  u
      :else                  (str u "/v1"))))

(defn provider-table []
  (str/join "\n"
            (for [[id {:keys [mode models]}] (sort-by first (configured-providers))]
              (format "  %-14s %-8s %s" id (name mode)
                      (str/join ", " (map :model-name models))))))
