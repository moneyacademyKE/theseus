(ns bb-agent.tool.read-args
  "Unknown-argument guard for read_file.

   read-file! destructures known keys and silently drops the rest, so a
   mis-keyed bound such as :start-line instead of :start_line degrades a
   bounded read into a full-file read with no signal at all. This namespace
   names every unrecognized key instead, so a bounded read can never
   silently widen. It lives outside file_io.clj because that module is
   frozen at its LOC exemption ceiling under bd-366c."
  (:require [bb-agent.tool.common :as common]
            [clojure.string :as str]))

(def allowed-keys
  "Keys read_file actually reads, plus the ones the dispatcher injects."
  #{:path :paths :start_line :end_line :offset :limit :hashlines
    :session/id :cwd})

(def ^:private kebab-aliases
  "Kebab-case spellings seen in the wild, mapped to the key that works."
  {:start-line :start_line
   :end-line :end_line})

(defn unknown-keys
  "Unrecognized top-level keys in read_file args, in stable order."
  [args]
  (if (map? args)
    (vec (remove allowed-keys (keys args)))
    []))

(defn guard
  "Error result naming every unrecognized key in args, or nil when clean."
  [args]
  (when-let [bad (seq (unknown-keys args))]
    (let [hints (keep #(when-let [k (kebab-aliases %)] (str % " -> " k)) bad)]
      (common/error-result
       "read_file"
       (str "unrecognized read_file arg: " (str/join ", " (map pr-str bad))
            (when (seq hints) (str " - did you mean " (str/join ", " hints) "?"))
            " - an unknown bound is dropped, which would silently read the whole file")
       {:unknown-keys (vec bad)
        :executed? false}))))

(defn guard-batch
  "Error result for the first :paths item carrying an unknown key, or nil."
  [args]
  (when (map? args)
    (first (keep #(when (map? %) (guard %)) (:paths args)))))
