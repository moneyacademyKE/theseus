(ns bb-agent.session-compact-append-race-test
  "bd-4efa - auto-slim compaction must ride the session lock (ADR 0103).

   The v187 flake was never lock contention. append-turn! ran
   compact-session-file! AFTER atomic-mutate-session! had released the lock, and
   compaction rebuilt the whole file from a snapshot taken through the UNLOCKED,
   mtime+size-cached load-turns. A turn appended inside that window vanished from
   the hot file and was never written to the archive either: gone from both, no
   recovery path.

   The invariant these tests hold is that every turn handed to append-turn!
   survives SOMEWHERE, hot file or archive, and that compaction never reads the
   session through an unlocked path."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.session :as session]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-home [prefix]
  (str (fs/create-temp-dir {:prefix (str "theseus-slim-" prefix "-")})))

(defn- turn [i]
  {:user/input (str "u" i)
   :assistant/final (str "a" i)
   :turn/id (str "t" i)
   :turn/started-at-ms (+ 1000 (long i))})

(defn- inputs [xs]
  (into #{} (keep :user/input) xs))

(defn- hot-raw
  "What actually reached the hot file, read past the mtime cache and past any
   with-redefs of load-turns."
  [home sid]
  (let [p (fs/path home "state" "sessions" (str sid ".edn"))]
    (when (fs/regular-file? p)
      (let [s (slurp (str p))]
        (if (str/blank? s) [] (edn/read-string s))))))

(defn- archived
  "Turns the archive actually holds, one EDN value per line."
  [home sid]
  (let [p (fs/path home "state" "sessions" "archive" (str sid ".edn.jsonl"))]
    (when (fs/regular-file? p)
      (->> (str/split-lines (slurp (str p)))
           (remove str/blank?)
           (mapv edn/read-string)))))

(defn- surviving [home sid]
  (into (inputs (hot-raw home sid)) (inputs (archived home sid))))

(defn- corrupt-count [home]
  (count (fs/glob (str home "/state/sessions") "*.corrupt-*")))

(deftest auto-slim-never-discards-a-concurrent-append
  (testing "a turn appended while compaction is mid-flight survives hot or archived"
    (let [home (tmp-home "race")
          sid "slim-race"
          orig-slim @#'session/slim-old-turn
          entered (atom 0)]
      (with-redefs [config/home (constantly home)
                    session/slim-old-turn (fn [t]
                                            (when (zero? (swap! entered inc))
                                              (Thread/sleep 800))
                                            (orig-slim t))]
        (try
          (session/save-turns! sid (mapv turn (range 14)))
          (let [a (future (session/append-turn! sid (turn 14)))]
            (Thread/sleep 150)
            (session/append-turn! sid (turn 15))
            @a)
          (let [expected (inputs (map turn (range 16)))
                seen (surviving home sid)]
            (is (pos? @entered) "the slow compaction under test actually ran")
            (is (= expected seen)
                (str "every appended turn must survive auto-slim; lost "
                     (pr-str (vec (remove seen expected)))
                     " hot=" (count (hot-raw home sid))
                     " archived=" (count (archived home sid))))
            (is (zero? (corrupt-count home))
                "a concurrent append is a race, not corruption"))
          (finally
            (fs/delete-tree home)))))))

(deftest compaction-reads-under-the-lock-not-through-the-unlocked-cache
  (testing "compact-session-file! never reaches for the unlocked load-turns"
    (let [home (tmp-home "locked")
          sid "slim-locked"]
      (with-redefs [config/home (constantly home)
                    session/load-turns (fn [_] (throw (ex-info "unlocked read" {:why :bd-4efa})))]
        (try
          (session/save-turns! sid (mapv turn (range 12)))
          (let [res (session/compact-session-file! sid {:keep-full 5})
                hot (hot-raw home sid)]
            (is (true? (:compacted? res)) "compaction completed without the unlocked reader")
            (is (= 7 (:archived-turns res 0)) "turns beyond keep-full reached the archive")
            (is (= 12 (count hot)) "slimmed turns stay in the hot file")
            (is (= 7 (count (filter :session/compacted? hot))) "exactly the old turns slimmed")
            (is (= 5 (count (remove :session/compacted? hot))) "the kept tail stays full")
            (is (= (inputs (map turn (range 12))) (surviving home sid))
                "nothing vanished between the two files"))
          (finally
            (fs/delete-tree home)))))))

(deftest concurrent-appends-with-auto-slim-armed-lose-nothing
  (testing "two appenders racing past the auto-slim threshold, cron against poller"
    (let [home (tmp-home "twowriters")
          sid "slim-two"
          orig-slim @#'session/slim-old-turn]
      (with-redefs [config/home (constantly home)
                    session/slim-old-turn (fn [t]
                                            (Thread/sleep 20)
                                            (orig-slim t))]
        (try
          (session/save-turns! sid (mapv turn (range 9)))
          (let [w1 (future (dotimes [i 6] (session/append-turn! sid (turn (+ 100 i)))))
                w2 (future (dotimes [i 6] (session/append-turn! sid (turn (+ 200 i)))))]
            @w1
            @w2
            (let [expected (inputs (concat (map turn (range 9))
                                           (map turn (range 100 106))
                                           (map turn (range 200 206))))
                  seen (surviving home sid)]
              (is (= expected seen)
                  (str "lost " (pr-str (vec (remove seen expected)))))
              (is (zero? (corrupt-count home))
                  "compaction must not quarantine a live session")))
          (finally
            (fs/delete-tree home)))))))

(deftest compaction-is-idempotent-and-archives-each-turn-once
  (testing "a second pass archives nothing a second time"
    (let [home (tmp-home "idempotent")
          sid "slim-idem"]
      (with-redefs [config/home (constantly home)]
        (try
          (session/save-turns! sid (mapv turn (range 12)))
          (let [first (session/compact-session-file! sid {:keep-full 5})
                second (session/compact-session-file! sid {:keep-full 5})]
            (is (true? (:compacted? first)))
            (is (= 7 (:archived-turns first 0)))
            (is (not (true? (:compacted? second))) "no fresh uncompacted turns left to archive")
            (is (= 7 (count (archived home sid))) "the archive holds one copy of each turn")
            (is (= (inputs (map turn (range 12))) (surviving home sid))))
          (finally
            (fs/delete-tree home)))))))
