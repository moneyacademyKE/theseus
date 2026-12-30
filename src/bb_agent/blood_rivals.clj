(ns bb-agent.blood-rivals
  "The in-tree rival bench: one workload, two implementations, one command.

  A crossover rule written in prose is an opinion. Both engines for the same
  job already ship here - the native Blood session-scan kernel and its
  pure-Babashka twin - so this runs one bounded corpus through each, prints
  both numbers side by side, and fails when the two disagree about the
  answer. Borrowed from Myaku's `demo/`, which ships the same server in Go so
  the comparison is not its own word."
  (:require [babashka.fs :as fs]
            [bb-agent.blood-session-scan :as scan]
            [clojure.string :as str]))

(def default-corpus
  "Where the session `.edn` logs live when no `:path` is given."
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/theseus/state/sessions"))

(def ^:private fallback-bin "/nonexistent/blood-session-scan")

(defn sample-files
  "A bounded, reproducible slice of an `.edn` corpus: smallest-first, skipping
  files under `:min-bytes` (default 1) and anything over `:max-bytes`, capped
  at `:files`."
  [{:keys [path files min-bytes max-bytes]
    :or {files 12 min-bytes 1 max-bytes 500000}}]
  (let [p (str (or path default-corpus))]
    (if (fs/regular-file? p)
      [p]
      (->> (fs/glob p "**.edn")
           (map str)
           (filter fs/regular-file?)
           (filter #(<= min-bytes (fs/size %) max-bytes))
           (sort-by #(fs/size %))
           (take files)
           vec))))

(defn- timed [f]
  (let [t (System/nanoTime)
        r (f)]
    {:ms (/ (double (- (System/nanoTime) t)) 1e6) :receipt r}))

(defn- sum-data [receipts]
  (reduce (fn [m r] (merge-with + m (or (:data r) {}))) {} receipts))

(defn run-engine
  "One engine over the sample, `n` times. Reports the best wall time, the
  summed forensic counts, and which engine answered (so a silent fallback
  cannot pass itself off as the kernel)."
  [files opts n]
  (let [runs (mapv (fn [_] (timed (fn [] (mapv #(scan/scan! % opts) files))))
                   (range (max 1 n)))
        receipts (vec (mapcat :receipt (take 1 runs)))        ms (apply min (map :ms runs))]
    {:ms (double ms)
     :engines (vec (distinct (map :engine receipts)))
     :ok? (every? :ok? receipts)
     :files (count files)
     :data (sum-data receipts)}))

(defn rivals!
  "Run the same corpus through the native kernel and its Babashka twin.
  `:agree?` is the receipt: the two answers must be identical."
  ([] (rivals! {}))
  ([opts]
   (let [n (long (or (:n opts) 3))
         files (sample-files opts)
         bytes (long (reduce + 0 (map fs/size files)))
         blood (run-engine files {:no-fallback? true} n)
         bb (run-engine files {:bin fallback-bin} n)]
     {:corpus (count files) :bytes bytes :n n
      :blood blood :babashka bb
      :agree? (= (:data blood) (:data bb))
      :ratio (when (pos? (:ms blood)) (/ (:ms bb) (:ms blood)))})))

(defn format-report [{:keys [corpus bytes n blood babashka agree? ratio]}]
  (str/join
   "\n"
   [(format "blood rivals: one workload, both engines (%d files, %d B, best of %d)"
            corpus bytes n)
    (format "  %-9s %9s %6s  %s" "engine" "ms" "files" "answered by")
    (format "  %-9s %9.2f %6d  %s" "blood" (:ms blood) (:files blood)
            (pr-str (:engines blood)))
    (format "  %-9s %9.2f %6d  %s" "babashka" (:ms babashka) (:files babashka)
            (pr-str (:engines babashka)))
    (format "  ratio     babashka/blood = %.2fx" (double (or ratio 0.0)))
    (format "  answers   %s" (if agree?
                               "identical - either engine is safe for this workload"
                               "DIFFERENT - the twin has drifted from the kernel"))
    (format "  counts    %s" (pr-str (:data blood)))]))
