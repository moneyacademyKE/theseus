(ns bb-agent.session-search
  "Fast, secret-redacted cross-session transcript search (v2.17.0, ADR 0218).

   Scans `<home>/state/sessions/*.edn` in mtime-descending order using a raw
   substring pre-filter before EDN parsing, bounded by `max-file-bytes` and a
   hard wall-clock deadline so mega-logs never stall or OOM."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.session :as session]
            [bb-agent.tool.common :as common]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import (java.io FileOutputStream)
           (java.nio.charset StandardCharsets)
           (java.util.zip GZIPOutputStream)))

(def ^:private default-limit 10)
(def ^:private max-limit 50)
(def ^:private default-max-file-bytes (* 12 1024 1024))
(def ^:private default-deadline-ms 1500)
(def ^:private max-snippet-chars 180)

(defn- default-sessions-dir []
  (fs/path (config/home) "state" "sessions"))

(defn- query-terms [q]
  (->> (str/split (str/lower-case (str/trim (str (or q "")))) #"\s+")
       (remove str/blank?)
       distinct
       vec))

(defn- matches-all-terms? [lower-text terms]
  (and (seq terms)
       (every? #(str/includes? lower-text %) terms)))

(defn- excerpt-around [text terms]
  (let [clean (-> (session/redact-secrets (str (or text "")))
                  (str/replace #"\s+" " ")
                  str/trim)
        lc (str/lower-case clean)
        pos (or (some #(str/index-of lc %) terms) 0)
        len (count clean)]
    (if (<= len max-snippet-chars)
      clean
      (let [half (quot max-snippet-chars 2)
            start (max 0 (min (- len max-snippet-chars) (- pos half)))
            end (min len (+ start max-snippet-chars))]
        (str (when (pos? start) "…")
             (subs clean start end)
             (when (< end len) "…"))))))

(defn- session-turns [parsed]
  (cond
    (vector? parsed) parsed
    (map? parsed) (or (:turns parsed) (:history parsed) [])
    :else []))

(defn- search-parsed-turns [sid turns terms role-filter]
  (let [want-user? (#{:any :user} role-filter)
        want-asst? (#{:any :assistant} role-filter)]
    (reduce-kv
     (fn [acc idx turn]
       (if-not (map? turn)
         acc
         (let [u (when want-user? (:user/input turn))
               a (when want-asst? (:assistant/final turn))
               ts (or (:created/at turn) (:ts turn))]
           (cond-> acc
             (and (string? u) (matches-all-terms? (str/lower-case u) terms))
             (conj {:session/id sid :turn/index idx :role :user
                    :created/at ts :snippet (excerpt-around u terms)})

             (and (string? a) (matches-all-terms? (str/lower-case a) terms))
             (conj {:session/id sid :turn/index idx :role :assistant
                    :created/at ts :snippet (excerpt-around a terms)})))))
     []
     (vec turns))))

(defn search-sessions
  "Search session transcripts under `sessions-dir` (default `<home>/state/sessions`)
   newest-first. Returns `{:query :count :files-scanned :skipped-large :skipped-corrupt :timed-out? :hits}`."
  ([query] (search-sessions query {}))
  ([query {:keys [sessions-dir session-prefix role limit max-file-bytes deadline-ms]}]
   (let [terms (query-terms query)
         dir (fs/path (or sessions-dir (default-sessions-dir)))
         cap (max 1 (min max-limit (long (or limit default-limit))))
         max-bytes (long (or max-file-bytes default-max-file-bytes))
         deadline (+ (System/nanoTime) (* 1000000 (long (or deadline-ms default-deadline-ms))))
         role-kw (case (some-> role name str/lower-case)
                   "user" :user
                   "assistant" :assistant
                   :any)
         pfx (when (and (string? session-prefix) (not (str/blank? session-prefix)))
               (str/lower-case session-prefix))]
     (if (or (empty? terms) (not (fs/directory? dir)))
       {:query (str (or query "")) :count 0 :files-scanned 0
        :skipped-large 0 :skipped-corrupt 0 :timed-out? false :hits []}
       (let [files (->> (fs/glob dir "*.edn")
                        (filter (fn [p]
                                  (let [nm (str/lower-case (str (fs/file-name p)))]
                                    (and (not (str/starts-with? nm "."))
                                         (or (nil? pfx) (str/starts-with? nm pfx))))))
                        (sort-by (fn [p]
                                   (- (try (.toMillis (fs/last-modified-time p))
                                           (catch Exception _e 0))))))]
         (loop [rem files
                hits []
                scanned 0
                skipped-large 0
                skipped-corrupt 0
                timed-out? false]
           (cond
             (or (empty? rem) (>= (count hits) cap))
             {:query (str query) :count (count hits) :files-scanned scanned
              :skipped-large skipped-large :skipped-corrupt skipped-corrupt
              :timed-out? timed-out? :hits (vec (take cap hits))}

             (and (pos? scanned) (> (System/nanoTime) deadline))
             {:query (str query) :count (count hits) :files-scanned scanned
              :skipped-large skipped-large :skipped-corrupt skipped-corrupt
              :timed-out? true :hits (vec (take cap hits))}

             :else
             (let [f (first rem)
                   sz (try (long (fs/size f)) (catch Exception _e 0))]
               (if (> sz max-bytes)
                 (recur (rest rem) hits scanned (inc skipped-large) skipped-corrupt timed-out?)
                 (let [raw (try (slurp (str f)) (catch Exception _e ::read-err))]
                   (cond
                     (= ::read-err raw)
                     (recur (rest rem) hits scanned skipped-large (inc skipped-corrupt) timed-out?)

                     (not (matches-all-terms? (str/lower-case raw) terms))
                     (recur (rest rem) hits (inc scanned) skipped-large skipped-corrupt timed-out?)

                     :else
                     (let [parsed (try (edn/read-string raw) (catch Exception _e ::edn-err))]
                       (if (= ::edn-err parsed)
                         (recur (rest rem) hits (inc scanned) skipped-large (inc skipped-corrupt) timed-out?)
                         (let [sid (str/replace (str (fs/file-name f)) #"\.edn$" "")
                               found (rseq (search-parsed-turns sid (session-turns parsed) terms role-kw))
                               room (- cap (count hits))]
                           (recur (rest rem)
                                  (into hits (take room found))
                                  (inc scanned)
                                  skipped-large
                                  skipped-corrupt
                                  timed-out?)))))))))))))))

(defn format-hits [{:keys [query count files-scanned skipped-large timed-out? hits]}]
  (str "Session Search for " (pr-str query) " — " count " hit(s) across " files-scanned " session(s)"
       (when (pos? (long (or skipped-large 0))) (str ", " skipped-large " large skipped"))
       (when timed-out? " [deadline reached]")
       (if (empty? hits)
         "\n(no matching turns)"
         (str "\n" (str/join "\n"
                             (map (fn [{:keys [session/id turn/index role snippet]}]
                                    (format "• %s#%d [%s]: %s" id index (name role) snippet))
                                  hits))))))

(defn handle-tool
  "Native `session_search` tool handler wired into `autonomy-wiring/tool-handlers`."
  [args]
  (let [q (str (or (:query args) ""))]
    (if (str/blank? q)
      (common/error-result "session_search" "session_search requires a non-empty :query" {})
      (let [res (search-sessions q {:session-prefix (:session_prefix args)
                                    :role (:role args)
                                    :limit (:limit args)})]
        (common/ok-result "session_search" (assoc res :output (format-hits res)))))))

(def ^:private default-compact-max-bytes (* 8 1024 1024))
(def ^:private default-keep-turns 40)

(defn- gzip-spit! [dest-path ^String content]
  (fs/create-dirs (fs/parent dest-path))
  (with-open [fos (FileOutputStream. (str dest-path))
              gz (GZIPOutputStream. fos)]
    (.write gz (.getBytes content StandardCharsets/UTF_8))))

(defn compact-sessions!
  "Archive oversized session `.edn` files (> `max-file-bytes`, default 8 MB)
   to `state/sessions/archive/<name>.<ts>.edn.gz` and atomically retain the
   newest `keep-turns` (default 40) turns (ADR 0224). Supports `:dry-run? true`."
  ([] (compact-sessions! {}))
  ([{:keys [sessions-dir max-file-bytes keep-turns dry-run? now-ms]}]
   (let [dir (fs/path (or sessions-dir (default-sessions-dir)))
         max-b (long (or max-file-bytes default-compact-max-bytes))
         keep-n (max 1 (long (or keep-turns default-keep-turns)))
         now (long (or now-ms (System/currentTimeMillis)))
         arch-dir (fs/path dir "archive")]
     (if-not (fs/directory? dir)
       {:dry-run? (boolean dry-run?) :candidates 0 :compacted 0 :skipped-corrupt 0
        :bytes-before 0 :bytes-after 0 :archives []}
       (let [oversized (->> (fs/glob dir "*.edn")
                            (remove #(str/starts-with? (str (fs/file-name %)) "."))
                            (filter (fn [p]
                                      (> (try (long (fs/size p)) (catch Exception _e 0)) max-b)))
                            (sort-by str)
                            vec)]
         (reduce
          (fn [acc f]
            (let [sz (try (long (fs/size f)) (catch Exception _e 0))
                  raw (try (slurp (str f)) (catch Exception _e ::read-err))
                  parsed (if (= ::read-err raw)
                           ::corrupt
                           (try (edn/read-string raw) (catch Exception _e ::corrupt)))]
              (if (= ::corrupt parsed)
                (update acc :skipped-corrupt inc)
                (let [turns (vec (session-turns parsed))
                      trimmed (if (> (count turns) keep-n)
                                (subvec turns (- (count turns) keep-n))
                                turns)
                      next-data (cond
                                  (vector? parsed) trimmed
                                  (map? parsed) (assoc parsed :turns trimmed)
                                  :else trimmed)
                      next-str (pr-str next-data)
                      next-bytes (long (alength (.getBytes next-str StandardCharsets/UTF_8)))
                      arch-path (str (fs/path arch-dir (str (fs/file-name f) "." now ".gz")))]
                  (if dry-run?
                    (-> acc
                        (update :candidates inc)
                        (update :bytes-before + sz)
                        (update :bytes-after + next-bytes))
                    (do
                      (gzip-spit! arch-path raw)
                      (aio/write-private-file! (str f) next-str)
                      (-> acc
                          (update :candidates inc)
                          (update :compacted inc)
                          (update :bytes-before + sz)
                          (update :bytes-after + next-bytes)
                          (update :archives conj arch-path))))))))
          {:dry-run? (boolean dry-run?) :candidates 0 :compacted 0 :skipped-corrupt 0
           :bytes-before 0 :bytes-after 0 :archives []}
          oversized))))))

(defn -main [& args]
  (let [sub (first args)]
    (cond
      (= sub "compact")
      (let [flags (set (rest args))
            res (compact-sessions! {:dry-run? (contains? flags "--dry-run")})]
        (println (format "Session Compact%s — candidates=%d compacted=%d bytes=%d->%d"
                         (if (:dry-run? res) " (dry-run)" "")
                         (:candidates res) (:compacted res)
                         (:bytes-before res) (:bytes-after res))))

      (or (nil? sub) (= sub "search"))
      (let [rest-args (if (= sub "search") (rest args) args)
            q (first rest-args)]
        (if (str/blank? (str q))
          (do (println "Usage: bb sessions [search <query> | compact [--dry-run]]") (System/exit 1))
          (println (format-hits (search-sessions q {})))))

      :else
      (do (println "Usage: bb sessions [search <query> | compact [--dry-run]]") (System/exit 1)))))
