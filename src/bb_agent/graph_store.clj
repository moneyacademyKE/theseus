(ns bb-agent.graph-store
  (:require [babashka.fs :as fs] [babashka.process :as proc] [bb-agent.kondo :as kondo] [clojure.edn :as edn]))

(def ^:dynamic *directory* (fs/path (System/getProperty "user.home") ".cache" "theseus" "graph"))
(defn- digest [s]
  (let [md (java.security.MessageDigest/getInstance "SHA-256")]
    (apply str (map #(format "%02x" (bit-and % 255)) (.digest md (.getBytes s "UTF-8"))))))

(defn location [root] (fs/path *directory* (str (digest (str root)) ".edn")))
(defn- identity-key [root config]
  [1 (str root) config (:out (proc/shell {:out :string :err :string} (kondo/bin!) "--version"))])

(defn load-index [root config]
  (try
    (let [p (location root)]
      (when (and (fs/regular-file? p) (not (fs/sym-link? p)))
        (let [s (slurp (str p)) body (subs s 65)]
          (when (= (subs s 0 64) (digest body))
            (let [[k data] (edn/read-string body)]
              (when (= k (identity-key root config)) data))))))
    (catch Exception _ nil)))

(defn save! [root config data]
  (try
    (fs/create-dirs *directory* {:posix-file-permissions "rwx------"})
    (let [body (pr-str [(identity-key root config) data])
          tmp (fs/create-temp-file {:dir *directory* :prefix "graph"})]
      (try
        (spit (str tmp) (str (digest body) "\n" body))
        (fs/move tmp (location root) {:atomic-move true :replace-existing true})
        (finally (fs/delete-if-exists tmp))))
    (catch Exception _ nil)))
