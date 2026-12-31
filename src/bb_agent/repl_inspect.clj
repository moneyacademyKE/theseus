(ns bb-agent.repl-inspect
  "Live namespace-dependency introspection and transitive dependent reload for
   `repl_eval` (ADR 0191, ADR 0195).

   Split out of bb-agent.repl under bd-366c so each module owns one concern
   and stays inside the 500 LOC ceiling without an exemption."
  (:require [babashka.fs :as fs]
            [bb-agent.repl-ops :as repl-ops]
            [bb-agent.repl-session :as repl-session]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(defn inspect-ns-deps!
  "Live runtime namespace dependency & reverse-dependent introspection (ADR 0191).
   Returns exact lexical `:ns/aliases`, non-core `:ns/refers`, and currently loaded
   `:ns/dependents` in the active nREPL session. Accepts `:target` ns or `:file`."
  [{:keys [target file cwd] :as opts}]
  (let [file-path (when (and (string? file) (not (str/blank? file)))
                    (if (or (str/starts-with? file "/") (str/starts-with? file "~"))
                      file
                      (str (fs/path (or cwd ".") file))))
        ns-s (if file (repl-ops/extract-file-ns file-path) (when (string? target) (str/trim target)))
        err #(hash-map :ok? false :action :inspect :inspect/kind :ns-deps :error %)]
    (if (or (and target file) (not (repl-ops/valid-sym-str? ns-s)) (str/includes? ns-s "/"))
      (err "inspect ns-deps requires a namespace in :target or one Clojure :file, not both")
      (let [code (str "(let [n '" ns-s " "
                      "      already? (boolean (find-ns n))] "
                      "  (when-not already? (require n)) "
                      "  (let [tns (find-ns n) "
                      "        aliases (into (sorted-map) (map (fn [[k v]] [(name k) (str (ns-name v))]) (ns-aliases tns))) "
                      "        refers (->> (ns-refers tns) "
                      "                    (keep (fn [[sym v]] "
                      "                            (let [src (some-> v meta :ns ns-name str)] "
                      "                              (when (and src (not= src \"clojure.core\")) [src (name sym)])))) "
                      "                    (reduce (fn [acc [src s]] (update acc src (fnil conj []) s)) (sorted-map)) "
                      "                    (into (sorted-map) (map (fn [[k vs]] [k (vec (sort vs))]))) "
                      "                    (take 64) (into (sorted-map))) "
                      "        deps (->> (all-ns) "
                      "                  (keep (fn [other] "
                      "                          (when (not= (ns-name other) n) "
                      "                            (let [via-alias (some #(= n (ns-name %)) (vals (ns-aliases other))) "
                      "                                  via-refer (some #(= tns (:ns (meta %))) (vals (ns-refers other)))] "
                      "                              (when (or via-alias via-refer) (str (ns-name other))))))) "
                      "                  sort vec)] "
                      "    (pr-str {:ns/name (str n) :ns/loaded-before? already? "
                      "             :ns/aliases aliases :ns/refers refers "
                      "             :ns/dependents (vec (take 64 deps)) "
                      "             :ns/dependent-count (count deps) "
                      "             :ns/truncated? (> (count deps) 64) "
                      "             :ns/dependents-scope :loaded-nrepl})))")
            res (repl-session/eval-in-session! (assoc opts :code code))
            parsed (when (:ok? res)
                     (try (edn/read-string (edn/read-string (:value res)))
                          (catch Exception e {:decode-error (ex-message e)})))
            tags {:action :inspect :inspect/kind :ns-deps :inspect/target ns-s}]
        (cond
          (not (:ok? res)) (merge res tags)
          (not (map? (:ns/aliases parsed)))
          (merge (err "No readable ns-deps map returned by nREPL") tags
                 (select-keys parsed [:decode-error]))
          :else (merge (dissoc res :value) tags parsed))))))

(defn reload-with-dependents!
  "Reload `ns` (or `:file`) and all transitive loaded reverse dependents in
   topological BFS order (ADR 0195), preserving `defonce` state and stopping on
   the first failing dependent."
  [{:keys [ns file cwd] :as opts}]
  (let [file-path (when (and (string? file) (not (str/blank? file)))
                    (if (or (str/starts-with? file "/") (str/starts-with? file "~"))
                      file
                      (str (fs/path (or cwd ".") file))))
        ns-s (or (some-> ns str str/trim not-empty)
                 (when file-path (repl-ops/extract-file-ns file-path)))
        err #(hash-map :ok? false :action :reload :reload-mode :reload-dependents :error %)]
    (if-not (repl-ops/valid-sym-str? ns-s)
      (err "reload requires a valid namespace symbol in :ns or a Clojure :file")
      (let [code (str "(let [root '" ns-s " "
                      "      sys? (fn [nm] (let [s (str nm)] "
                      "                      (or (= s \"user\") (clojure.string/starts-with? s \"clojure.\") "
                      "                          (clojure.string/starts-with? s \"babashka.\") (clojure.string/starts-with? s \"sci.\")))) "
                      "      direct-deps (fn [target] "
                      "                    (let [tns (find-ns target)] "
                      "                      (->> (all-ns) "
                      "                           (keep (fn [other] "
                      "                                   (let [onm (ns-name other)] "
                      "                                     (when (and (not= onm target) (not (sys? onm)) "
                      "                                                (or (some #(= target (ns-name %)) (vals (ns-aliases other))) "
                      "                                                    (some #(= tns (:ns (meta %))) (vals (ns-refers other))))) "
                      "                                       onm)))) "
                      "                           sort vec))) "
                      "      order (loop [q [root] seen #{root} acc []] "
                      "              (if (or (empty? q) (>= (count acc) 32)) "
                      "                acc "
                      "                (let [cur (first q) "
                      "                      nxt (remove seen (direct-deps cur))] "
                      "                  (recur (into (subvec q 1) nxt) (into seen nxt) (into acc (take (- 32 (count acc)) nxt))))))] "
                      "  (require root :reload) "
                      "  (loop [rem order done []] "
                      "    (if-let [d (first rem)] "
                      "      (let [fail (try (require d :reload) nil (catch Exception e (or (ex-message e) (str e))))] "
                      "        (if fail "
                      "          (pr-str {:reloaded-ns (str root) :reloaded-dependents done :dependent-count (count done) "
                      "                   :failed-dependent {:ns (str d) :error fail}}) "
                      "          (recur (next rem) (conj done (str d))))) "
                      "      (pr-str {:reloaded-ns (str root) :reloaded-dependents done :dependent-count (count done) "
                      "               :failed-dependent nil}))))")
            res (repl-session/eval-in-session! (assoc opts :code code))
            parsed (when (:ok? res)
                     (try (edn/read-string (edn/read-string (:value res)))
                          (catch Exception e {:decode-error (ex-message e)})))
            tags {:action :reload :reloaded-ns ns-s :reload-mode :reload-dependents}]
        (cond
          (not (:ok? res)) (merge res tags)
          (not (vector? (:reloaded-dependents parsed)))
          (merge (err "No readable reload-dependents receipt returned by nREPL") tags
                 (select-keys parsed [:decode-error]))
          (:failed-dependent parsed)
          (merge (dissoc res :value) tags parsed
                 {:ok? false :error (str "Dependent reload failed for " (get-in parsed [:failed-dependent :ns])
                                         ": " (get-in parsed [:failed-dependent :error]))})
          :else (merge (dissoc res :value) tags parsed))))))