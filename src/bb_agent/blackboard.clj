(ns bb-agent.blackboard
  "Swarm Shared Blackboard, TTL Resource Leases & Manifest-Verified Handoffs (v1.27.0).

   Provides atomic file-locked Compare-And-Swap blackboard entries, auto-expiring
   :exclusive/:shared resource leases with wait-cycle deadlock detection,
   SHA-256 digest-verified worker handoffs, and lightweight peer Agent Mail."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [clojure.edn :as edn])
  (:import [java.security MessageDigest]))

(def ^:private empty-board
  {:kv {} :leases {} :handoffs {} :mail []})

(defn- board-path []
  (str (fs/path (config/home) "state" "blackboard.edn")))

(defn- read-board-raw []
  (let [p (board-path)]
    (or (when (fs/regular-file? p)
          (try (edn/read-string (slurp p))
               (catch Exception e
                 (binding [*out* *err*]
                   (println (str "[blackboard] malformed board: " (.getMessage e))))
                 nil)))
        empty-board)))

(defn- mutate-board! [f]
  (fs/create-dirs (fs/path (config/home) "state"))
  (aio/with-file-lock (str (board-path) ".lock")
    (fn []
      (let [cur (merge empty-board (read-board-raw))
            res (f cur)]
        (aio/write-private-file! (board-path) (pr-str (:board res)))
        (:result res)))))

(defn- now-ms-or [opt]
  (long (or opt (System/currentTimeMillis))))

(defn- prune-expired [leases now]
  (into {}
        (for [[res entries] leases
              :let [live (vec (filter #(> (long (:expires-at %)) (long now)) entries))]
              :when (seq live)]
          [res live])))

;; ── Compare-And-Swap Shared Blackboard ───────────────────────────────────────

(defn bb-get [k]
  (get-in (read-board-raw) [:kv (str k)]))

(defn bb-snapshot []
  (read-board-raw))

(defn cas-put!
  "Atomically write `k` -> `value` iff current `:version` matches `expected-version` (0 for new)."
  [k value expected-version owner]
  (let [key-str (str k)
        exp-v (long expected-version)]
    (mutate-board!
     (fn [b]
       (let [cur (get-in b [:kv key-str])
             cur-v (long (or (:version cur) 0))]
         (if (not= cur-v exp-v)
           {:board b
            :result {:ok? false
                     :error :version-conflict
                     :key key-str
                     :expected-version exp-v
                     :current-version cur-v}}
           (let [next-v (inc cur-v)
                 entry {:value value
                        :version next-v
                        :owner (str owner)
                        :updated-at (now-ms-or nil)}]
             {:board (assoc-in b [:kv key-str] entry)
              :result (assoc entry :ok? true :key key-str)})))))))

;; ── TTL File/Symbol Claim Leases & Deadlock Detection ────────────────────────

(defn acquire-lease!
  "Acquire :exclusive or :shared lease on `resource` for `owner` with `ttl-ms`."
  ([resource owner] (acquire-lease! resource owner {}))
  ([resource owner {:keys [mode ttl-ms now-ms] :or {mode :exclusive ttl-ms 300000}}]
   (let [res (str resource)
         own (str owner)
         m (keyword mode)
         now (now-ms-or now-ms)
         exp (+ now (long (max 1 ttl-ms)))]
     (mutate-board!
      (fn [b]
        (let [leases (prune-expired (:leases b) now)
              active (get leases res [])
              others (remove #(= own (:owner %)) active)
              conflict? (if (= m :exclusive)
                          (seq others)
                          (some #(= :exclusive (:mode %)) others))]
          (if conflict?
            {:board (assoc b :leases leases)
             :result {:ok? false
                      :error :lease-conflict
                      :resource res
                      :holders (mapv :owner others)}}
            (let [entry {:owner own :mode m :acquired-at now :expires-at exp}
                  nxt-list (conj (vec others) entry)]
              {:board (assoc b :leases (assoc leases res nxt-list))
               :result (assoc entry :ok? true :resource res)}))))))))

(defn renew-lease!
  "Extend TTL of an existing lease held by `owner` on `resource`."
  ([resource owner] (renew-lease! resource owner {}))
  ([resource owner {:keys [ttl-ms now-ms] :or {ttl-ms 300000}}]
   (let [res (str resource)
         own (str owner)
         now (now-ms-or now-ms)]
     (mutate-board!
      (fn [b]
        (let [leases (prune-expired (:leases b) now)
              active (get leases res [])
              found (first (filter #(= own (:owner %)) active))]
          (if-not found
            {:board (assoc b :leases leases)
             :result {:ok? false :error :no-such-lease :resource res}}
            (let [exp (+ now (long (max 1 ttl-ms)))
                  nxt (mapv #(if (= own (:owner %)) (assoc % :expires-at exp) %) active)]
              {:board (assoc b :leases (assoc leases res nxt))
               :result {:ok? true :resource res :owner own :expires-at exp}}))))))))

(defn release-lease! [resource owner]
  (let [res (str resource)
        own (str owner)]
    (mutate-board!
     (fn [b]
       (let [active (get-in b [:leases res] [])
             kept (vec (remove #(= own (:owner %)) active))
             nxt-leases (if (seq kept) (assoc (:leases b) res kept) (dissoc (:leases b) res))]
         {:board (assoc b :leases nxt-leases)
          :result {:ok? true :resource res :owner own}})))))

(defn sweep-expired-leases!
  "Prune all leases whose :expires-at <= `now-ms`; returns {:swept N :active-resources M}."
  ([] (sweep-expired-leases! (System/currentTimeMillis)))
  ([now-ms]
   (let [now (now-ms-or now-ms)]
     (mutate-board!
      (fn [b]
        (let [before (reduce + 0 (map count (vals (:leases b))))
              pruned (prune-expired (:leases b) now)
              after (reduce + 0 (map count (vals pruned)))]
          {:board (assoc b :leases pruned)
           :result {:swept (- before after)
                    :active-leases after
                    :active-resources (count pruned)}}))))))

(defn detect-wait-cycles
  "Detect wait-for cycles among {:waiter :holder} edges; returns vector of cyclic chains."
  [wait-edges]
  (let [adj (reduce (fn [m {:keys [waiter holder]}]
                      (update m (str waiter) (fnil conj #{}) (str holder)))
                    {}
                    wait-edges)]
    (loop [nodes (keys adj) cycles []]
      (if (empty? nodes)
        cycles
        (let [start (first nodes)
              found (loop [cur start seen []]
                      (if (some #{cur} seen)
                        (conj seen cur)
                        (when-let [nxt (first (get adj cur))]
                          (recur nxt (conj seen cur)))))]
          (recur (rest nodes) (cond-> cycles found (conj found))))))))

;; ── SHA-256 Manifest-Verified Handoffs ───────────────────────────────────────

(defn- file-sha256 [path]
  (if (fs/regular-file? path)
    (let [md (MessageDigest/getInstance "SHA-256")
          bs (.digest md (java.nio.file.Files/readAllBytes (fs/path path)))]
      (apply str (map #(format "%02x" (bit-and 0xff (long %))) bs)))
    :missing))

(defn create-handoff!
  "Create a handoff packet with SHA-256 file manifest digests."
  [{:keys [from to workspace files summary]}]
  (let [id (str "ho-" (subs (str (random-uuid)) 0 8))
        manifest (into {} (for [rel files
                                :let [p (str (fs/path workspace (str rel)))]]
                            [(str rel) (file-sha256 p)]))
        packet {:id id
                :from (str from)
                :to (str to)
                :summary (str (or summary ""))
                :manifest manifest
                :status :pending
                :created-at (now-ms-or nil)}]
    (mutate-board!
     (fn [b]
       {:board (assoc-in b [:handoffs id] packet)
        :result packet}))))

(defn accept-handoff!
  "Verify every manifest file SHA-256 matches `workspace` on disk before accepting."
  [handoff-id workspace]
  (mutate-board!
   (fn [b]
     (if-let [ho (get-in b [:handoffs (str handoff-id)])]
       (let [drifted (vec (for [[rel expected] (:manifest ho)
                                :let [actual (file-sha256 (str (fs/path workspace rel)))]
                                :when (not= expected actual)]
                            rel))]
         (if (seq drifted)
           {:board b
            :result {:ok? false :error :handoff-drift :id handoff-id :drifted-files drifted}}
           (let [accepted (assoc ho :status :accepted :accepted-at (now-ms-or nil))]
             {:board (assoc-in b [:handoffs (str handoff-id)] accepted)
              :result (assoc accepted :ok? true)})))
       {:board b :result {:ok? false :error :unknown-handoff :id handoff-id}}))))

;; ── Lightweight Agent Mail ───────────────────────────────────────────────────

(defn post-mail! [from to body]
  (let [msg {:id (str "m-" (subs (str (random-uuid)) 0 8))
             :from (str from)
             :to (str to)
             :body (str body)
             :ack? false
             :ts (now-ms-or nil)}]
    (mutate-board!
     (fn [b]
       {:board (update b :mail #(vec (take-last 200 (conj (vec %) msg))))
        :result msg}))))

(defn poll-mail [recipient]
  (let [target (str recipient)]
    (->> (:mail (read-board-raw))
         (filter #(and (not (:ack? %)) (or (= target (:to %)) (= "all" (:to %)))))
         vec)))

(defn ack-mail! [msg-id]
  (mutate-board!
   (fn [b]
     (let [nxt (mapv #(if (= (str msg-id) (:id %)) (assoc % :ack? true) %) (:mail b))]
       {:board (assoc b :mail nxt)
        :result {:ok? true :id (str msg-id)}}))))

(defn format-blackboard-status []
  (let [b (read-board-raw)
        unread (count (remove :ack? (:mail b)))
        lease-cnt (reduce + 0 (map count (vals (prune-expired (:leases b) (System/currentTimeMillis)))))]
    (str "🧵 **Swarm Blackboard** — kv=`" (count (:kv b)) "` keys, "
         "leases=`" lease-cnt "`, handoffs=`" (count (:handoffs b)) "`, "
         "unread mail=`" unread "`")))

(defn -main [& _]
  (println (format-blackboard-status)))
