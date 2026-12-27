(ns bb-agent.blood-sync-cli
  "Pure-args + read-only-beads CLI over `bb-agent.blood-bankai-sync`.

  Two rules hold across this namespace:

    * The Beads file is READ-ONLY. It is slurped and parsed with clojure.edn;
      nothing here writes, re-keys or re-serialises it, and no Beads verb is
      ever called. The only state this CLI can change is inside the
      BloodBankai store, and only under `--apply`.
    * A dry run is the default. `--apply` is a flag an operator has to type,
      so a mistyped command line cannot create tasks.

  `-main` returns an exit code instead of calling System/exit, so the
  behaviour is testable; a `bb.edn` task wrapper does the exiting."
  (:require [bb-agent.blood-bankai-sync :as bbs]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def usage
  (str "usage: bb blood:sync [--beads-file PATH] [--apply] [--limit N] [--help]\n"
       "\n"
       "  --beads-file PATH  Beads EDN file to read (read-only; never written)\n"
       "  --apply            create the missing BloodBankai tasks (default: dry run)\n"
       "  --limit N          sync only the first N beads\n"
       "  --help             this text"))

;; --- args ------------------------------------------------------------------

(defn parse-args
  "Split command line arguments into an options map.

  Flags: --beads-file PATH, --apply, --limit N, --help (or -h).
  `--beads-file=PATH` and `--limit=N` are accepted as well.

  An unknown flag is reported as :unknown and a flag whose value is missing
  or malformed is reported as :error. A typo must never look like a
  successful run."
  [args]
  (loop [[a & more :as all] (seq args)
         opts {:beads-file nil :apply? false :limit nil :help? false
               :unknown nil :error nil}]
    (cond
      (nil? all)
      opts

      (or (= a "--help") (= a "-h"))
      (recur (seq more) (assoc opts :help? true))

      (= a "--apply")
      (recur (seq more) (assoc opts :apply? true))

      (= a "--beads-file")
      (if (nil? (first more))
        (assoc opts :error "--beads-file needs a path")
        (recur (seq (rest more)) (assoc opts :beads-file (str (first more)))))

      (str/starts-with? a "--beads-file=")
      (recur (seq more) (assoc opts :beads-file (subs a (count "--beads-file="))))

      (= a "--limit")
      (if (nil? (first more))
        (assoc opts :error "--limit needs a number")
        (let [n (parse-long (str/trim (str (first more))))]
          (if (and n (pos? n))
            (recur (seq (rest more)) (assoc opts :limit n))
            (assoc opts :error "--limit must be a positive integer"))))

      (str/starts-with? a "--limit=")
      (let [n (parse-long (str/trim (subs a (count "--limit="))))]
        (if (and n (pos? n))
          (recur (seq more) (assoc opts :limit n))
          (assoc opts :error "--limit must be a positive integer")))

      :else
      (assoc opts :unknown (str a)))))

;; --- read-only beads -------------------------------------------------------

(defn- ->bead-vec
  "A vector of bead maps out of a payload that may be a vector or a map keyed
  by bead id. The map key supplies the id when the bead itself has none."
  [x]
  (cond
    (vector? x) (vec x)
    (map? x) (let [v (mapv (fn [[k v]]
                             (if (map? v)
                               (assoc v :id (or (:id v) (str k)))
                               v))
                           x)]
               (when (every? map? v) v))
    :else nil))

(defn- normalize-beads
  "The bead list inside a parsed payload, or nil when the shape is not one
  this CLI understands.

  A vector of bead maps is the payload itself. A map carrying :tasks or
  :beads holds the list under that key. A map of bead maps keyed by bead id
  is accepted too, because that is the shape a Beads store uses."
  [data]
  (cond
    (vector? data) (vec data)
    (map? data) (cond
                  (contains? data :tasks) (->bead-vec (:tasks data))
                  (contains? data :beads) (->bead-vec (:beads data))
                  :else (->bead-vec data))
    :else nil))

(defn load-beads-readonly
  "Read the Beads EDN file at `path` and return the bead list.

  The file is opened for reading and parsed with clojure.edn, so this
  function cannot write to it. The payload may be a vector of bead maps or a
  map carrying :tasks or :beads; a map of bead maps keyed by bead id is
  accepted too, and the key supplies the id when the bead lacks one.

  Returns {:ok? bool :beads [...] :count n :path str :error nil-or-keyword}."
  [path]
  (if (str/blank? (str path))
    {:ok? false :beads [] :count 0 :path (str path) :error :no-path}
    (let [f (java.io.File. ^String (str path))]
      (cond
        (not (.exists f))
        {:ok? false :beads [] :count 0 :path (str path) :error :file-missing}

        (.isDirectory f)
        {:ok? false :beads [] :count 0 :path (str path) :error :not-a-file}

        :else
        (let [data (try
                     (edn/read-string (slurp f))
                     (catch Throwable _ ::unreadable))]
          (if (= ::unreadable data)
            {:ok? false :beads [] :count 0 :path (str path) :error :unreadable}
            (let [beads (normalize-beads data)]
              (if (nil? beads)
                {:ok? false :beads [] :count 0 :path (str path) :error :invalid-shape}
                {:ok? true :beads beads :count (count beads) :path (str path)
                 :error nil}))))))))

;; --- one run ---------------------------------------------------------------

(defn run-sync
  "Run one sync and return a result map.

  {:ok? bool :mode :dry-run|:apply :path str :beads-count int
   :total-count int :limited? bool :planned [...] :created [...] :skipped [...]
   :error nil-or-keyword}

  The Beads file is only ever read. The BloodBankai store is written only
  when opts say :apply? is true."
  [opts]
  (let [opts (or opts {})
        path (:beads-file opts)
        loaded (load-beads-readonly path)
        apply? (boolean (:apply? opts))]
    (if-not (:ok? loaded)
      {:ok? false :mode (if apply? :apply :dry-run) :path path
       :beads-count 0 :total-count 0 :limited? false
       :planned [] :created [] :skipped [] :error (:error loaded)}
      (let [all-beads (:beads loaded)
            limit (:limit opts)
            beads (if (and limit (> (count all-beads) limit))
                    (vec (take limit all-beads))
                    all-beads)
            r (try
                (bbs/sync! beads {:dry-run? (not apply?)})
                (catch Throwable _ {:ok? false :created [] :skipped []
                                    :planned [] :error :exception}))]
        {:ok? (boolean (:ok? r))
         :mode (if apply? :apply :dry-run)
         :path path
         :beads-count (count beads)
         :total-count (count all-beads)
         :limited? (not= (count beads) (count all-beads))
         :planned (vec (:planned r))
         :created (vec (:created r))
         :skipped (vec (:skipped r))
         :error (:error r)}))))

;; --- rendering -------------------------------------------------------------

(defn- error-text
  "One line of prose for a failure keyword."
  [error path]
  (case error
    :file-missing (str "beads file not found: " path)
    :not-a-file (str "beads path is not a file: " path)
    :unreadable (str "could not parse beads file: " path)
    :invalid-shape (str "beads file has an unrecognised shape: " path)
    :no-path "no beads file given (--beads-file PATH)"
    :binary-missing "bloodbankai binary not found"
    :list-failed "could not read the bloodbankai store"
    :create-failed "one or more tasks could not be created"
    :exception "the sync failed unexpectedly"
    (str "failed: " error)))

(defn format-result
  "A concise, one-line human-readable summary of one run."
  [result]
  (let [{:keys [mode path beads-count total-count limited? planned created
                skipped error]} result]
    (if error
      (str "blood-sync: failed - " (error-text error path))
      (str "blood-sync: " (if (= mode :apply) "apply" "dry run")
           " - " (if limited?
                   (str beads-count " of " total-count " bead(s)")
                   (str beads-count " bead(s)"))
           " from " path
           ": " (if (= mode :apply)
                  (str (count created) " created, " (count skipped) " skipped")
                  (str (count planned) " to create, " (count skipped) " skipped"))))))

;; --- the entry point -------------------------------------------------------

(defn -main
  "Run the CLI and return an exit code: 0 on success, 1 on failure.

  Dry run by default: the Beads file is read, the plan is printed and
  nothing is created. `--apply` creates the missing tasks."
  [& args]
  (let [opts (parse-args args)]
    (cond
      (:help? opts)
      (do (println usage) 0)

      (:unknown opts)
      (do (println (str "blood-sync: unknown argument " (:unknown opts)))
          (println usage)
          1)

      (:error opts)
      (do (println (str "blood-sync: " (:error opts)))
          (println usage)
          1)

      (nil? (:beads-file opts))
      (do (println "blood-sync: no beads file given (--beads-file PATH)")
          (println usage)
          1)

      :else
      (let [result (run-sync opts)]
        (println (format-result result))
        (if (:ok? result) 0 1)))))