(ns ajent.chatgpt.vault
  "One encrypted PKCS12 file per machine. Never put OAuth tokens in cfg or env."
  (:require [clojure.data.json :as json])
  (:import [java.nio.file Files Path CopyOption StandardCopyOption StandardOpenOption]
           [java.nio.file.attribute FileAttribute PosixFilePermissions]
           [java.nio.channels FileChannel]
           [java.security KeyStore]
           [javax.crypto.spec SecretKeySpec]
           [java.util Arrays UUID]))

(def ^:dynamic *directory*
  (.toPath (java.io.File. (System/getProperty "user.home") ".ajent")))
(def ^:dynamic *password* nil)

(defn- attrs [mode]
  (into-array FileAttribute
              (when (.contains (.supportedFileAttributeViews (.getFileSystem ^Path *directory*)) "posix")
                [(PosixFilePermissions/asFileAttribute (PosixFilePermissions/fromString mode))])))

(defn- file [^String name] (.resolve ^Path *directory* name))

(defn- unlock [path]
  (let [ks (KeyStore/getInstance "PKCS12")]
    (if (Files/exists path (make-array java.nio.file.LinkOption 0))
      (try
        (with-open [in (Files/newInputStream path (make-array java.nio.file.OpenOption 0))]
          (.load ks in *password*))
        (let [bytes (.getEncoded (.getKey ks "sessions" *password*))]
          (json/read-str (String. bytes "UTF-8") :key-fn keyword))
        (catch Exception _
          (throw (ex-info "Cannot unlock aJent credentials. Check your local passphrase." {}))))
      {:host (str "urn:uuid:" (UUID/randomUUID)) :accounts {}})))

(defn- save! [path state]
  ;; Store the serialized record as a protected secret-key entry. Java handles
  ;; encryption and integrity. A crash before rename leaves the old file intact.
  (let [ks (KeyStore/getInstance "PKCS12")
        bytes (.getBytes (json/write-str state) "UTF-8")
        tmp (Files/createTempFile ^Path *directory* "session-" ".tmp" (attrs "rw-------"))]
    (try
      (.load ks nil *password*)
      (.setKeyEntry ks "sessions" (SecretKeySpec. bytes "HmacSHA256") *password* nil)
      (with-open [out (Files/newOutputStream tmp (make-array java.nio.file.OpenOption 0))]
        (.store ks out *password*))
      (Files/move tmp path (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE
                                                  StandardCopyOption/REPLACE_EXISTING]))
      (finally (Files/deleteIfExists tmp)))))

(defn transact!
  "f returns [next-state result]. Lock before reading so concurrent processes
   never submit the same rotating refresh token twice."
  [f]
  (when-not *password* (throw (ex-info "Credential vault is locked." {})))
  (locking #'transact!
    (Files/createDirectories *directory* (attrs "rwx------"))
    (with-open [channel (FileChannel/open (file "sessions.lock")
                                          (into-array java.nio.file.OpenOption
                                                      [StandardOpenOption/CREATE StandardOpenOption/WRITE]))
                lock (.lock channel)]
      (let [path (file "sessions.p12")
            old (unlock path)
            [state result] (f old)]
        (when (or (not= old state) (not (.exists (.toFile path))))
          (save! path state))
        result))))

(defn with-password [f]
  (let [console (or (System/console)
                    (throw (ex-info "Run the standalone JAR in an interactive terminal to unlock ChatGPT." {})))
        new? (not (.exists (.toFile (file "sessions.p12"))))
        password (.readPassword console (if new? "Create a local aJent passphrase (12+ characters): "
                                            "Local aJent passphrase: ") (object-array 0))]
    (try
      (when (< (count password) 12)
        (throw (ex-info "A local passphrase of at least 12 characters is required." {})))
      (when new?
        (let [again (.readPassword console "Confirm local passphrase: " (object-array 0))]
          (try
            (when-not (Arrays/equals ^chars password ^chars again)
              (throw (ex-info "Passphrases differ." {})))
            (finally (when again (Arrays/fill ^chars again (char 0)))))))
      (binding [*password* password] (f))
      (finally (when password (Arrays/fill ^chars password (char 0)))))))
