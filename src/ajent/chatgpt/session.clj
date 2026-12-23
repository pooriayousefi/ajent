(ns ajent.chatgpt.session
  "CLI account management and serialized access-token rotation."
  (:require [ajent.chatgpt.oauth :as oauth]
            [ajent.chatgpt.vault :as vault]))

(def usage-url "https://chatgpt.com/settings/usage")

(defn- profile [label]
  (when-not (and (string? label) (re-matches #"[A-Za-z0-9_-]{1,48}" label))
    (throw (IllegalArgumentException. "Choose a short account name using letters, digits, - or _.")))
  (keyword label))

(defn- signed-out [account]
  (select-keys account [:client :sub :email :iss]))

(defn- read-state [] (vault/transact! (fn [s] [s s])))

(defn accounts! []
  (let [{:keys [accounts active]} (read-state)]
    (when (empty? accounts) (println "No registered accounts. Run ajent login."))
    (doseq [[label a] accounts]
      (println (if (= active (name label)) "*" " ") (name label)
               (:email a) (cond (:access a) "signed in" (:disabled a) "plan disabled" :else "signed out")))))

(defn login! [label]
  ;; Leave the prior registration untouched until the browser flow succeeds.
  (let [{:keys [host accounts active]} (read-state)
        id (profile (or label active "default"))
        old (get accounts id)
        account (oauth/login! host old)]
    (vault/transact!
     (fn [s]
       (when (or (not= old (get-in s [:accounts id]))
                 (some (fn [[k v]] (and (not= k id) (= (:client v) (:client account))))
                       (:accounts s)))
         (throw (ex-info "Registration changed or already saved. Check ajent accounts." {})))
       [(-> s (assoc :active (name id)) (assoc-in [:accounts id] account)) nil]))
    (println "Signed in with ChatGPT as" (name id) (:email account))
    (when (:disabled account)
      (println "Plan access disabled. Run ajent login again to grant permission."))
    (println "Manage plan usage at" usage-url)))

(defn logout! [label]
  (let [confirmed
        (vault/transact!
         (fn [{:keys [accounts active] :as state}]
           (let [id (profile (or label active "default"))
                 account (get accounts id)]
             (if-not (:refresh account)
               [(if account (assoc-in state [:accounts id] (signed-out account)) state) true]
               (let [ok (try (oauth/revoke! account) (catch Exception _ false))]
                 [(assoc-in state [:accounts id] (signed-out account)) ok])))))]
    (println "Signed out locally.")
    (when-not confirmed
      (println "Remote revocation unconfirmed. Disconnect aJent in ChatGPT Settings."))))

(defn selected []
  (let [{:keys [accounts active]} (read-state)]
    (when-not (and active (:access (get accounts (keyword active))))
      (throw (ex-info "Sign in first with ajent login." {})))
    active))

(defn access! [label]
  ;; Pin each running conversation to its original label. Another terminal
  ;; can change the default without silently moving this session's history.
  (let [path [:accounts (profile label)]
        token
        (vault/transact!
         (fn [s]
           (let [account (get-in s path)]
             (cond
               (nil? (:refresh account)) [s nil]
               (> (:expires account) (+ 60 (oauth/now))) [s (:access account)]
               :else
               (try
                 (let [fresh (oauth/refresh! account)]
                   [(assoc-in s path fresh) (:access fresh)])
                 (catch clojure.lang.ExceptionInfo e
                   (if (:expired (ex-data e))
                     [(assoc-in s path (signed-out account)) nil]
                     (throw e))))))))]
    (or token (throw (ex-info (str "Run ajent login " label " to renew access.") {})))))

(defn command! [[command label & extra]]
  (when (or (seq extra) (and label (not (#{"login" "logout"} command))))
    (throw (IllegalArgumentException. "Unexpected account command arguments.")))
  (case command
    "login" (login! label)
    "logout" (logout! label)
    "accounts" (accounts!)))
