(ns bb-agent.repl-trace
  "Programmable time-travel value inspector & structural timeline diffs for
   `repl_eval {:action \"trace\"}` (v2.29.0, ADR 0230).

   Zero new dependencies — runs inside the live Babashka nREPL session via:
   - Idempotent, lossless `alter-var-root` var/namespace instrumentation
   - Bounded 512-frame total-order timeline retaining live Clojure values
     (`:idx`, `:parent-idx`, `:depth`, `:fn`, `:args`, `:ret`, `:error`, `:ms`)
   - Deep `:path` value inspection & `:def` pinning into the live REPL
   - Structural `clojure.data/diff` across any two points in time (`from-idx` <-> `to-idx`)
     or single-frame input->output (`idx` alone diffs `(first args)` vs `ret`)."
  (:require [bb-agent.clj-delims :as clj-delims]
            [bb-agent.clj-load :as clj-load]
            [bb-agent.repl-flowbook :as flowbook]
            [bb-agent.repl-ops :as repl-ops]
            [bb-agent.repl-session :as rs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [edamame.core :as edamame]))

(def ^:private runtime-install-code
  "(do
     (create-ns 'theseus.repl.trace)
     (when-not (find-var 'theseus.repl.trace/ready?)
       (require 'clojure.data)
       (require 'clojure.datafy)
       (intern 'theseus.repl.trace 'originals (atom {}))
       (intern 'theseus.repl.trace 'timeline (atom []))
       (intern 'theseus.repl.trace 'seq-id (atom -1))
       (intern 'theseus.repl.trace (with-meta '*parent-idx* {:dynamic true}) nil)
       (intern 'theseus.repl.trace (with-meta '*depth* {:dynamic true}) 0)
       (intern 'theseus.repl.trace 'preview
               (fn [x max-ch]
                 (try (let [s (binding [*print-level* 4 *print-length* 16] (pr-str x))]
                        (if (> (count s) max-ch) (str (subs s 0 max-ch) \"...\") s))
                      (catch Exception _e \"<unprintable>\"))))
       (intern 'theseus.repl.trace 'nav-path
               (fn [v path]
                 (reduce (fn [cur seg]
                           (cond
                             (nil? cur) (reduced nil)
                             (map? cur) (get cur seg)
                             (and (integer? seg) (sequential? cur))
                             (if (and (>= seg 0) (< seg (count cur))) (nth cur seg) (reduced nil))
                             (set? cur) (get cur seg)
                             :else (reduced nil)))
                         v path)))
       (intern 'theseus.repl.trace 'record!
               (fn [frame]
                 (swap! @(find-var 'theseus.repl.trace/timeline)
                        (fn [xs] (vec (take-last 512 (conj xs frame)))))))
       (intern 'theseus.repl.trace 'wrap-var!
               (fn [v]
                 (let [m (meta v)
                       qname (str (ns-name (:ns m)) \"/\" (name (:name m)))
                       origs @(find-var 'theseus.repl.trace/originals)]
                   (cond
                     (:macro m) nil
                     (not (fn? @v)) nil
                     (contains? @origs qname) qname
                     :else
                     (let [orig @v
                           seq-a @(find-var 'theseus.repl.trace/seq-id)
                           pvar (find-var 'theseus.repl.trace/*parent-idx*)
                           dvar (find-var 'theseus.repl.trace/*depth*)
                           rec! @(find-var 'theseus.repl.trace/record!)]
                       (swap! origs assoc qname orig)
                       (alter-var-root v
                         (constantly
                           (fn [& args]
                             (let [idx (swap! seq-a inc)
                                   pidx @pvar
                                   d @dvar
                                   thr (.getName (Thread/currentThread))
                                   t0 (System/nanoTime)
                                   ts (str (java.time.Instant/now))]
                               (try
                                 (let [ret (with-bindings {pvar idx dvar (inc d)} (apply orig args))
                                       ms (/ (double (Math/round (* (/ (double (- (System/nanoTime) t0)) 1e6) 1000.0))) 1000.0)]
                                   (rec! {:idx idx :parent-idx pidx :depth d :thread thr :fn qname
                                          :args (vec args) :ret ret :error nil :ms ms :ts ts})
                                   ret)
                                 (catch Throwable t
                                   (let [ms (/ (double (Math/round (* (/ (double (- (System/nanoTime) t0)) 1e6) 1000.0))) 1000.0)]
                                     (rec! {:idx idx :parent-idx pidx :depth d :thread thr :fn qname
                                            :args (vec args) :ret nil
                                            :error {:type (.getName (class t))
                                                    :message (or (.getMessage t) (str t))
                                                    :data (when (instance? clojure.lang.IExceptionInfo t) (ex-data t))}
                                            :ms ms :ts ts}))
                                   (throw t)))))))
                       qname)))))
       (intern 'theseus.repl.trace 'trace-target!
               (fn [target-str]
                 (let [wrap! @(find-var 'theseus.repl.trace/wrap-var!)]
                   (if (clojure.string/includes? target-str \"/\")
                     (let [[ns-s _] (clojure.string/split target-str #\"/\" 2)]
                       (try (require (symbol ns-s)) (catch Exception _e nil))
                       (if-let [v (resolve (symbol target-str))]
                         (if-let [q (wrap! v)] [q] [])
                         {:error (str \"Var not found: \" target-str)}))
                     (do
                       (try (require (symbol target-str)) (catch Exception _e nil))
                       (if-let [n (find-ns (symbol target-str))]
                         (vec (keep (fn [[_ v]] (wrap! v)) (sort-by key (ns-publics n))))
                         {:error (str \"Namespace not found: \" target-str)}))))))
       (intern 'theseus.repl.trace 'untrace-target!
               (fn [target-str]
                 (let [origs @(find-var 'theseus.repl.trace/originals)
                       targets (cond
                                 (or (nil? target-str) (clojure.string/blank? target-str)) (keys @origs)
                                 (clojure.string/includes? target-str \"/\") (if (contains? @origs target-str) [target-str] [])
                                 :else (filter #(clojure.string/starts-with? % (str target-str \"/\")) (keys @origs)))]
                   (vec (for [q (sort targets)]
                          (do (when-let [v (resolve (symbol q))]
                                (when-let [orig (get @origs q)]
                                  (alter-var-root v (constantly orig))))
                              (swap! origs dissoc q)
                              q))))))
       (intern 'theseus.repl.trace 'frame-summary
               (fn [f]
                 (let [pv @(find-var 'theseus.repl.trace/preview)]
                   (cond-> {:idx (:idx f) :parent-idx (:parent-idx f) :depth (:depth f)
                            :thread (:thread f) :fn (:fn f) :ms (:ms f) :args (pv (:args f) 180)}
                     (:error f) (assoc :error (:error f))
                     (not (:error f)) (assoc :ret (pv (:ret f) 180))))))
       (intern 'theseus.repl.trace 'edn-safe
               (fn edn-safe [x depth]
                 (cond
                   (or (nil? x) (boolean? x) (number? x) (string? x) (keyword? x) (symbol? x)) x
                   (> depth 6) (@(find-var 'theseus.repl.trace/preview) x 120)
                   (map? x) (into {} (map (fn [[k v]] [(edn-safe k (inc depth)) (edn-safe v (inc depth))])) (take 64 x))
                   (vector? x) (mapv #(edn-safe % (inc depth)) (take 64 x))
                   (set? x) (set (map #(edn-safe % (inc depth)) (take 64 x)))
                   (sequential? x) (mapv #(edn-safe % (inc depth)) (take 64 x))
                   :else (let [df (try (clojure.datafy/datafy x) (catch Exception _e x))]
                           (if (and (not (identical? df x)) (or (map? df) (coll? df)))
                             (edn-safe df (inc depth))
                             {:unreadable (.getName (class x)) :preview (@(find-var 'theseus.repl.trace/preview) x 120)})))))
       (intern 'theseus.repl.trace 'ready? true))
     :trace-ready)")

(defn- eval-edn! [opts code]
  (let [full (str "(do " runtime-install-code " " code ")")
        res (rs/eval-in-session! (assoc opts :code full))]
    (if-not (:ok? res)
      res
      (try
        (assoc (dissoc res :value) :parsed (edn/read-string (edn/read-string (:value res))))
        (catch Exception e
          (assoc res :ok? false :error (str "Failed to decode trace payload: " (ex-message e))))))))

(defn- normalize-path [p]
  (cond
    (nil? p) []
    (vector? p) p
    (sequential? p) (vec p)
    (string? p) (try (let [v (edn/read-string p)] (if (vector? v) v [v]))
                     (catch Exception _e [p]))
    :else [p]))

(defn- op-trace! [opts target]
  (if-not (repl-ops/valid-sym-str? target)
    {:ok? false :action :trace :trace/op :trace :error "trace requires a valid namespace or ns/var in :target"}
    (let [r (eval-edn! opts (str "(let [res (@(find-var 'theseus.repl.trace/trace-target!) " (pr-str target) ")]"
                                 " (pr-str (if (map? res) res {:traced res :count (count res)})))"))
          p (:parsed r)]
      (cond
        (not (:ok? r)) (assoc r :action :trace :trace/op :trace)
        (:error p) (assoc (dissoc r :parsed) :ok? false :action :trace :trace/op :trace :error (:error p))
        :else (merge (dissoc r :parsed) {:action :trace :trace/op :trace :trace/target target
                                         :trace/traced (:traced p) :trace/count (:count p)})))))

(defn- op-untrace! [opts target]
  (let [t (some-> target str str/trim not-empty)]
    (if (and t (not (repl-ops/valid-sym-str? t)))
      {:ok? false :action :trace :trace/op :untrace :error "untrace :target must be a valid namespace or ns/var"}
      (let [r (eval-edn! opts (str "(let [u (@(find-var 'theseus.repl.trace/untrace-target!) " (pr-str t) ")]"
                                   " (pr-str {:untraced u :count (count u)}))"))
            p (:parsed r)]
        (if-not (:ok? r)
          (assoc r :action :trace :trace/op :untrace)
          (merge (dissoc r :parsed) {:action :trace :trace/op :untrace
                                     :trace/untraced (:untraced p) :trace/count (:count p)}))))))

(defn- parse-error-of
  "When `code` is present but does not read as Clojure, return the enriched
   rejection: the line, the column and a caret snippet. Otherwise nil.

   A bare \"requires valid Clojure expression(s)\" cost a whole round per guess,
   because it named no position and no remedy."
  [code]
  (when (and (string? code) (not (str/blank? code)))
    (try
      (edamame/parse-string-all code {:all true :auto-resolve {:current 'user}
                                      :readers (fn [_] identity)})
      nil
      (catch Exception e
        {:error (str "trace run: :code does not read as Clojure - "
                     (:error (clj-delims/enrich-parse-error code e)))
         :parse/error true}))))

(defn- op-run! [opts target code keep?]
  (cond
    (not (repl-ops/valid-sym-str? target))
    {:ok? false :action :trace :trace/op :run :error "trace run requires a valid namespace or ns/var in :target"}

    (or (not (string? code)) (str/blank? code)
        (parse-error-of code))
    (let [pe (parse-error-of code)]
      {:ok? false :action :trace :trace/op :run
       :error (or (:error pe)
                   "trace run requires valid Clojure expression(s) in :code")})

    ;; A form that PARSES but cannot LOAD is refused before load-string sees it:
    ;; otherwise the macroexpander throws the same fault on every retry. The
    ;; delimiter verdict above stays the delimiter verdict (bd-978f / bd-6473).
    (some? (clj-load/reason code))
    {:ok? false :action :trace :trace/op :run
     :error (str "trace run: Clojure will not load: " (clj-load/reason code))}

    :else
    (let [r (eval-edn! opts
              (str "(let [traced (@(find-var 'theseus.repl.trace/trace-target!) " (pr-str target) ")]"
                   " (if (map? traced)"
                   "   (pr-str traced)"
                   "   (let [tl @(find-var 'theseus.repl.trace/timeline)"
                   "         start-n (count @tl)"
                   "         pv @(find-var 'theseus.repl.trace/preview)"
                   "         fs @(find-var 'theseus.repl.trace/frame-summary)"
                   "         outcome (try {:ok? true :val (load-string " (pr-str code) ")}"
                   "                      (catch Throwable t {:ok? false :err {:type (.getName (class t)) :message (or (.getMessage t) (str t))}})"
                   "                      (finally " (when-not keep? (str "(@(find-var 'theseus.repl.trace/untrace-target!) " (pr-str target) ")")) "))"
                   "         added (vec (drop start-n @tl))]"
                   "     (pr-str {:traced traced :ok? (:ok? outcome)"
                   "              :result (when (:ok? outcome) (pv (:val outcome) 600))"
                   "              :error (:err outcome)"
                   "              :frame-count (count added)"
                   "              :frames (mapv fs (take 30 added))}))))"))
          p (:parsed r)]
      (cond
        (not (:ok? r)) (assoc r :action :trace :trace/op :run)
        (and (:error p) (nil? (:frames p))) (assoc (dissoc r :parsed) :ok? false :action :trace :trace/op :run :error (:error p))
        :else (merge (dissoc r :parsed)
                     {:ok? (boolean (:ok? p)) :action :trace :trace/op :run
                      :trace/target target :trace/traced (:traced p)
                      :trace/result (:result p) :trace/error (:error p)
                      :trace/frame-count (:frame-count p) :trace/frames (:frames p)}
                     (when-not (:ok? p) {:error (str "Traced code threw: " (get-in p [:error :message]))}))))))

(defn- op-timeline! [opts {:keys [fn-filter thread-filter query only-errors? from-idx to-idx limit]}]
  (let [lim (max 1 (min 100 (long (or limit 30))))
        r (eval-edn! opts
            (str "(let [tl @@(find-var 'theseus.repl.trace/timeline)"
                 "      fs @(find-var 'theseus.repl.trace/frame-summary)"
                 "      fn-q " (pr-str (some-> fn-filter str str/trim str/lower-case not-empty))
                 "      thr-q " (pr-str (some-> thread-filter str str/trim str/lower-case not-empty))
                 "      txt-q " (pr-str (some-> query str str/trim str/lower-case not-empty))
                 "      only-err? " (boolean only-errors?)
                 "      lo " (if (integer? from-idx) from-idx "nil")
                 "      hi " (if (integer? to-idx) to-idx "nil")
                 "      matched (->> tl"
                 "                   (filter (fn [f]"
                 "                             (and (or (nil? lo) (>= (:idx f) lo))"
                 "                                  (or (nil? hi) (<= (:idx f) hi))"
                 "                                  (or (not only-err?) (some? (:error f)))"
                 "                                  (or (nil? thr-q) (clojure.string/includes? (clojure.string/lower-case (str (:thread f))) thr-q))"
                 "                                  (or (nil? fn-q) (clojure.string/includes? (clojure.string/lower-case (str (:fn f))) fn-q)))))"
                 "                   (map fs)"
                 "                   (filter (fn [sf]"
                 "                             (or (nil? txt-q)"
                 "                                 (clojure.string/includes? (clojure.string/lower-case (pr-str sf)) txt-q))))"
                 "                   vec)]"
                 " (pr-str {:total (count tl) :matched (count matched) :frames (vec (take-last " lim " matched))}))"))
        p (:parsed r)]
    (if-not (:ok? r)
      (assoc r :action :trace :trace/op :timeline)
      (merge (dissoc r :parsed) {:action :trace :trace/op :timeline
                                 :trace/total (:total p) :trace/matched (:matched p)
                                 :trace/frames (:frames p)}))))

(defn- op-inspect! [opts {:keys [idx field path def-sym]}]
  (cond
    (not (integer? idx))
    {:ok? false :action :trace :trace/op :inspect :error "trace inspect requires integer :idx"}

    (and def-sym (not (repl-ops/valid-sym-str? (str def-sym))))
    {:ok? false :action :trace :trace/op :inspect :error "trace inspect :def must be a valid Clojure symbol"}

    :else
    (let [fld (keyword (str/lower-case (str (or field "ret"))))
          pvec (normalize-path path)
          r (eval-edn! opts
              (str "(let [tl @@(find-var 'theseus.repl.trace/timeline)"
                   "      f (first (filter #(= " idx " (:idx %)) tl))]"
                   " (if-not f"
                   "   (pr-str {:error \"Frame not found for idx: " idx "\"})"
                   "   (let [nav @(find-var 'theseus.repl.trace/nav-path)"
                   "         pv @(find-var 'theseus.repl.trace/preview)"
                   "         root (case " (pr-str fld) " :args (:args f) :arg0 (first (:args f)) :error (:error f) (:ret f))"
                   "         v (nav root '" (pr-str pvec) ")"
                   "         pinned " (if def-sym
                                       (str "(do (intern *ns* '" (str/trim (str def-sym)) " v) (str (ns-name *ns*) \"/\" '" (str/trim (str def-sym)) "))")
                                       "nil") "]"
                   "     (pr-str (cond-> {:idx (:idx f) :fn (:fn f) :field " (pr-str fld) " :path '" (pr-str pvec)
                   "                      :type (if (nil? v) \"nil\" (.getName (class v)))"
                   "                      :value (pv v 1200)}"
                   "               (counted? v) (assoc :count (count v))"
                   "               (map? v) (assoc :keys (vec (take 40 (keys v))))"
                   "               (meta v) (assoc :meta (pv (meta v) 240))"
                   "               pinned (assoc :pinned pinned))))))"))
          p (:parsed r)]
      (cond
        (not (:ok? r)) (assoc r :action :trace :trace/op :inspect)
        (:error p) (assoc (dissoc r :parsed) :ok? false :action :trace :trace/op :inspect :error (:error p))
        :else (merge (dissoc r :parsed) {:action :trace :trace/op :inspect} p)))))

(defn- op-diff! [opts {:keys [idx from-idx to-idx field path]}]
  (let [single? (and (integer? idx) (nil? from-idx) (nil? to-idx))
        a-idx (if single? idx from-idx)
        b-idx (if single? idx to-idx)]
    (if-not (and (integer? a-idx) (integer? b-idx))
      {:ok? false :action :trace :trace/op :diff
       :error "trace diff requires integer :from-idx and :to-idx (or integer :idx for single-frame arg0->ret diff)"}
      (let [fld (keyword (str/lower-case (str (or field "ret"))))
            pvec (normalize-path path)
            r (eval-edn! opts
                (str "(let [tl @@(find-var 'theseus.repl.trace/timeline)"
                     "      fa (first (filter #(= " a-idx " (:idx %)) tl))"
                     "      fb (first (filter #(= " b-idx " (:idx %)) tl))]"
                     " (cond"
                     "   (nil? fa) (pr-str {:error \"Frame not found for idx: " a-idx "\"})"
                     "   (nil? fb) (pr-str {:error \"Frame not found for idx: " b-idx "\"})"
                     "   :else"
                     "   (let [nav @(find-var 'theseus.repl.trace/nav-path)"
                     "         pv @(find-var 'theseus.repl.trace/preview)"
                     "         va (nav " (if single? "(first (:args fa))" (str "(case " (pr-str fld) " :args (:args fa) :arg0 (first (:args fa)) :error (:error fa) (:ret fa))")) " '" (pr-str pvec) ")"
                     "         vb (nav " (if single? "(:ret fb)" (str "(case " (pr-str fld) " :args (:args fb) :arg0 (first (:args fb)) :error (:error fb) (:ret fb))")) " '" (pr-str pvec) ")"
                     "         [l r both] (clojure.data/diff va vb)]"
                     "     (pr-str (cond-> {:equal? (= va vb)"
                     "                      :mode " (if single? ":frame-in-out" ":cross-frame")
                     "                      :before/idx (:idx fa) :before/fn (:fn fa)"
                     "                      :after/idx (:idx fb) :after/fn (:fn fb)"
                     "                      :path '" (pr-str pvec) "}"
                     "               (some? l) (assoc :only-in-before (pv l 800))"
                     "               (some? r) (assoc :only-in-after (pv r 800))"
                     "               (some? both) (assoc :in-both (pv both 400)))))))"))
            p (:parsed r)]
        (cond
          (not (:ok? r)) (assoc r :action :trace :trace/op :diff)
          (:error p) (assoc (dissoc r :parsed) :ok? false :action :trace :trace/op :diff :error (:error p))
          :else (merge (dissoc r :parsed) {:action :trace :trace/op :diff} p))))))

(defn- op-clear! [opts]
  (let [r (eval-edn! opts "(do (reset! @(find-var 'theseus.repl.trace/timeline) []) (reset! @(find-var 'theseus.repl.trace/seq-id) -1) (pr-str {:cleared true}))")]
    (if-not (:ok? r)
      (assoc r :action :trace :trace/op :clear)
      (assoc (dissoc r :parsed) :action :trace :trace/op :clear :trace/cleared? true))))

(defn- op-status! [opts]
  (let [r (eval-edn! opts "(let [o @@(find-var 'theseus.repl.trace/originals) tl @@(find-var 'theseus.repl.trace/timeline)] (pr-str {:traced (vec (sort (keys o))) :frame-count (count tl) :error-count (count (filter :error tl))}))")
        p (:parsed r)]
    (if-not (:ok? r)
      (assoc r :action :trace :trace/op :status)
      (merge (dissoc r :parsed) {:action :trace :trace/op :status
                                 :trace/traced (:traced p)
                                 :trace/frame-count (:frame-count p)
                                 :trace/error-count (:error-count p)}))))

(defn- op-stack! [opts idx]
  (if-not (integer? idx)
    {:ok? false :action :trace :trace/op :stack :error "trace stack requires integer :idx"}
    (let [r (eval-edn! opts
              (str "(let [tl @@(find-var 'theseus.repl.trace/timeline)"
                   "      by-id (into {} (map (juxt :idx identity) tl))"
                   "      fs @(find-var 'theseus.repl.trace/frame-summary)]"
                   " (if-not (contains? by-id " idx ")"
                   "   (pr-str {:error \"Frame not found for idx: " idx "\"})"
                   "   (let [chain (loop [cur (get by-id " idx ") seen #{} acc []]"
                   "                 (if (or (nil? cur) (contains? seen (:idx cur)) (>= (count acc) 64))"
                   "                   (vec (reverse acc))"
                   "                   (recur (when-let [p (:parent-idx cur)] (get by-id p))"
                   "                          (conj seen (:idx cur)) (conj acc (fs cur)))))]"
                   "     (pr-str {:idx " idx " :depth (count chain) :stack chain}))))"))
          p (:parsed r)]
      (cond
        (not (:ok? r)) (assoc r :action :trace :trace/op :stack)
        (:error p) (assoc (dissoc r :parsed) :ok? false :action :trace :trace/op :stack :error (:error p))
        :else (merge (dissoc r :parsed) {:action :trace :trace/op :stack
                                         :trace/idx (:idx p) :trace/depth (:depth p) :trace/stack (:stack p)})))))

(defn- op-stats! [opts]
  (let [r (eval-edn! opts
            "(let [tl @@(find-var 'theseus.repl.trace/timeline)
                   rnd (fn [x] (/ (double (Math/round (* (double x) 1000.0))) 1000.0))
                   stats (->> (group-by :fn tl)
                              (map (fn [[f xs]]
                                     (let [ms (vec (sort (map #(double (or (:ms %) 0.0)) xs)))
                                           n (count ms) tot (reduce + 0.0 ms)]
                                       {:fn f :calls n :errors (count (filter :error xs))
                                        :total-ms (rnd tot) :mean-ms (rnd (/ tot (double n)))
                                        :p95-ms (rnd (nth ms (min (dec n) (long (Math/floor (* 0.95 (dec n)))))))
                                        :max-ms (rnd (peek ms))})))
                              (sort-by (comp - :total-ms)) vec)]
               (pr-str {:total-frames (count tl) :fn-count (count stats) :stats stats}))")
        p (:parsed r)]
    (if-not (:ok? r)
      (assoc r :action :trace :trace/op :stats)
      (merge (dissoc r :parsed) {:action :trace :trace/op :stats
                                 :trace/total-frames (:total-frames p)
                                 :trace/fn-count (:fn-count p)
                                 :trace/stats (:stats p)}))))

(defn- op-find! [opts code limit]
  (cond
    (or (not (string? code)) (str/blank? code)
          (= ::bad (try (edamame/parse-string code {:all true :auto-resolve {:current 'user} :readers (fn [_] identity)})
                        (catch Exception _e ::bad))))
    {:ok? false :action :trace :trace/op :find :error "trace find requires a valid Clojure predicate form in :code"}

    (some? (clj-load/reason code))
    {:ok? false :action :trace :trace/op :find
     :error (str "trace find: Clojure will not load: " (clj-load/reason code))}

    :else
    (let [lim (max 1 (min 100 (long (or limit 30))))
          r (eval-edn! opts
              (str "(let [tl @@(find-var 'theseus.repl.trace/timeline)"
                   "      fs @(find-var 'theseus.repl.trace/frame-summary)"
                   "      pred (load-string " (pr-str code) ")"
                   "      matched (vec (keep (fn [f] (when (try (boolean (pred f)) (catch Exception _e false)) (fs f))) tl))]"
                   " (pr-str {:total (count tl) :matched (count matched) :frames (vec (take-last " lim " matched))}))"))
          p (:parsed r)]
      (if-not (:ok? r)
        (assoc r :action :trace :trace/op :find)
        (merge (dissoc r :parsed) {:action :trace :trace/op :find
                                   :trace/total (:total p) :trace/matched (:matched p)
                                   :trace/frames (:frames p)})))))

(defn- fetch-edn-frames! [opts]
  (eval-edn! opts
    "(let [tl @@(find-var 'theseus.repl.trace/timeline)
           es @(find-var 'theseus.repl.trace/edn-safe)]
       (pr-str (mapv (fn [f] (-> f (update :args es 0) (update :ret es 0) (update :error es 0))) tl)))"))

(defn- op-save! [opts file-path title notes]
  (if (or (not (string? file-path)) (str/blank? file-path))
    {:ok? false :action :trace :trace/op :save :error "trace save requires a destination path in :file"}
    (let [r (fetch-edn-frames! opts)]
      (if-not (:ok? r)
        (assoc r :action :trace :trace/op :save)
        (let [w (flowbook/write-archive! file-path (:parsed r) {:title title :notes notes})]
          (assoc (dissoc r :parsed) :action :trace :trace/op :save
                 :trace/file (:file w) :trace/frame-count (:frame-count w) :trace/bytes (:bytes w)))))))

(defn- op-load! [opts file-path]
  (let [loaded (flowbook/read-archive file-path)]
    (if-not (:ok? loaded)
      {:ok? false :action :trace :trace/op :load :error (:error loaded)}
      (let [frames (get-in loaded [:flowbook :frames])
            max-id (reduce max -1 (keep :idx frames))
            r (eval-edn! opts
                (str "(do (reset! @(find-var 'theseus.repl.trace/timeline) '" (pr-str frames) ")"
                     "    (reset! @(find-var 'theseus.repl.trace/seq-id) " max-id ")"
                     "    (pr-str {:loaded " (count frames) "}))"))]
        (if-not (:ok? r)
          (assoc r :action :trace :trace/op :load)
          (assoc (dissoc r :parsed) :action :trace :trace/op :load
                 :trace/file (str file-path) :trace/loaded (count frames)))))))

(defn- op-flowbook! [opts {:keys [file title notes format]}]
  (if (or (not (string? file)) (str/blank? file))
    {:ok? false :action :trace :trace/op :flowbook :error "trace flowbook requires a destination path in :file (.html or .md)"}
    (let [r (fetch-edn-frames! opts)]
      (if-not (:ok? r)
        (assoc r :action :trace :trace/op :flowbook)
        (let [exp (flowbook/export-flowbook! file {:title title :notes notes :format format :frames (:parsed r)})]
          (assoc (dissoc r :parsed) :action :trace :trace/op :flowbook
                 :trace/file (:file exp) :trace/format (:format exp)
                 :trace/frame-count (:frame-count exp) :trace/bytes (:bytes exp)))))))

(defn- op-graph! [opts]
  (let [r (fetch-edn-frames! opts)]
    (if-not (:ok? r) (assoc r :action :trace :trace/op :graph)
      (merge (dissoc r :parsed) {:action :trace :trace/op :graph} (flowbook/build-call-graph (:parsed r))))))

(defn- op-lens! [opts kind]
  (let [r (fetch-edn-frames! opts)]
    (if-not (:ok? r) (assoc r :action :trace :trace/op :lens)
      (merge (dissoc r :parsed) {:action :trace :trace/op :lens} (flowbook/extract-io-lens (:parsed r) {:kind kind})))))

(defn handle-trace!
  "Dispatch `repl_eval {:action \"trace\" :op ...}` operations."
  [{:keys [op target code keep? fn-filter thread-filter query only-errors? idx from-idx to-idx field path def-sym file title notes format kind limit] :as opts}]
  (let [norm-op (some-> (or op "status") name str/lower-case (str/replace "_" "-"))]
    (case norm-op
      "trace" (op-trace! opts target)
      "untrace" (op-untrace! opts target)
      "run" (op-run! opts target code keep?)
      "timeline" (op-timeline! opts {:fn-filter fn-filter :thread-filter thread-filter :query query
                                     :only-errors? only-errors? :from-idx from-idx :to-idx to-idx :limit limit})
      "inspect" (op-inspect! opts {:idx idx :field field :path path :def-sym def-sym})
      "diff" (op-diff! opts {:idx idx :from-idx from-idx :to-idx to-idx :field field :path path})
      "stack" (op-stack! opts idx)
      "stats" (op-stats! opts)
      "find" (op-find! opts code limit)
      "save" (op-save! opts file title notes)
      "load" (op-load! opts file)
      "flowbook" (op-flowbook! opts {:file file :title title :notes notes :format format})
      "graph" (op-graph! opts)
      "lens" (op-lens! opts kind)
      "clear" (op-clear! opts)
      "status" (op-status! opts)
      {:ok? false :action :trace :error (str "Unknown trace op: " norm-op " (use: trace, untrace, run, timeline, inspect, diff, stack, stats, find, save, load, flowbook, graph, lens, clear, status)")})))

(defn- arg* [m k]
  (let [n (name k), u (str/replace n "-" "_")]
    (some #(when (contains? m %) (get m %)) [k n (keyword u) u])))

(defn handle-trace-args!
  "Extract trace arguments from raw `repl_eval` `args` map and dispatch."
  [args {:keys [cwd session-id timeout-ms nrepl-port]}]
  (handle-trace!
   {:op (arg* args :op) :target (arg* args :target) :code (arg* args :code)
    :keep? (boolean (or (arg* args :keep?) (arg* args :keep)))
    :fn-filter (arg* args :fn) :thread-filter (arg* args :thread) :query (arg* args :query)
    :only-errors? (boolean (or (arg* args :only-errors?) (arg* args :only-errors)))
    :idx (arg* args :idx) :from-idx (arg* args :from-idx) :to-idx (arg* args :to-idx)
    :field (arg* args :field) :path (arg* args :path) :def-sym (arg* args :def)
    :file (arg* args :file) :title (arg* args :title) :notes (arg* args :notes)
    :format (arg* args :format) :kind (arg* args :kind) :limit (arg* args :limit) :ns (arg* args :ns)
    :cwd cwd :session-id session-id :timeout-ms timeout-ms :nrepl-port nrepl-port}))
