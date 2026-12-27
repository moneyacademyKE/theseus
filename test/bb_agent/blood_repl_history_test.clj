(ns bb-agent.blood-repl-history-test
  (:require [babashka.fs :as fs]
            [bb-agent.blood-repl :as br]
            [bb-agent.blood-repl-history :as h]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(def ^:dynamic *tmp-dir* nil)

(use-fixtures :each
  (fn [f]
    (let [dir (fs/create-temp-dir {:prefix "blood-repl-history-"})]
      (binding [*tmp-dir* dir]
        (try
          (f)
          (finally
            (fs/delete-tree dir)))))))

(defn- tmp-path
  "Path of a scratch file inside the current test's temp directory."
  [name]
  (str (fs/path *tmp-dir* name)))

(defn- write-corrupt-bytes!
  "Write bytes that are not valid UTF-8, so a reader sees a corrupt file."
  [path]
  (with-open [out (java.io.FileOutputStream. (str path))]
    (.write out (byte-array [(unchecked-byte 0xC3) (unchecked-byte 0x28)]))))

(defn- dir-entries
  "Names of the files in the current test's temp directory."
  []
  (map fs/file-name (fs/list-dir *tmp-dir*)))

(def sample-def "pub fn triple(n: i64) -> i64 { n * 3 }")

(deftest default-max-history-test
  (is (= 200 h/default-max-history)))

(deftest push-history-appends-test
  (is (= ["a"] (h/push-history [] "a" 10)))
  (is (= ["a" "b"] (h/push-history ["a"] "b" 10)))
  (is (vector? (h/push-history [] "a" 10))))

(deftest push-history-drops-blanks-test
  (is (= ["a"] (h/push-history ["a"] "" 10)))
  (is (= ["a"] (h/push-history ["a"] "   " 10)))
  (is (= ["a"] (h/push-history ["a"] nil 10)))
  (is (= [] (h/push-history [] "" 10))))

(deftest push-history-drops-consecutive-duplicates-test
  (is (= ["a"] (h/push-history ["a"] "a" 10)))
  (is (= ["a" "b"] (h/push-history ["a" "b"] "b" 10)))
  (testing "a non-consecutive repeat survives"
    (is (= ["a" "b" "a"] (h/push-history ["a" "b"] "a" 10)))))

(deftest push-history-caps-at-max-n-test
  (is (= ["b" "c"] (h/push-history ["a" "b"] "c" 2)))
  (is (= ["d"] (h/push-history ["a" "b" "c"] "d" 1)))
  (is (= [] (h/push-history ["a"] "b" 0)))
  (is (= [] (h/push-history ["a"] "b" -1))))

(deftest push-history-default-cap-test
  (let [hist (reduce (fn [acc i] (h/push-history acc (str "line-" i)))
                      []
                      (range 250))]
    (is (= 200 (count hist)))
    (is (= "line-249" (peek hist)))
    (is (= "line-50" (first hist)))))

(deftest push-history-is-pure-test
  (let [before ["a"]
        after (h/push-history before "b" 10)]
    (is (= ["a"] before))
    (is (= ["a" "b"] after))
    (is (not (identical? before after)))))

(deftest load-history-missing-file-test
  (is (= [] (h/load-history (tmp-path "nope.txt"))))
  (is (= [] (h/load-history (tmp-path "no/such/dir/nope.txt")))))

(deftest load-history-corrupt-file-test
  (let [path (tmp-path "corrupt.txt")]
    (write-corrupt-bytes! path)
    (is (= [] (h/load-history path)))))

(deftest load-history-directory-test
  (is (= [] (h/load-history (str *tmp-dir*)))))

(deftest load-history-reads-lines-test
  (let [path (tmp-path "history.txt")]
    (spit path "a\nb\nc\n")
    (is (= ["a" "b" "c"] (h/load-history path)))
    (spit path "")
    (is (= [] (h/load-history path)))
    (spit path "a\n\nb\n")
    (is (= ["a" "b"] (h/load-history path)))
    (spit path "a\na\nb\n")
    (is (= ["a" "b"] (h/load-history path)))))

(deftest load-history-caps-at-max-n-test
  (let [path (tmp-path "history.txt")]
    (spit path "a\nb\nc\n")
    (is (= ["b" "c"] (h/load-history path 2)))))

(deftest append-history!-writes-file-test
  (let [path (tmp-path "history.txt")]
    (is (= ["a"] (h/append-history! path "a" {})))
    (is (fs/regular-file? path))
    (is (= "a\n" (slurp path)))))

(deftest append-history!-creates-parent-dirs-test
  (let [path (tmp-path "nested/deep/history.txt")]
    (h/append-history! path "a" {})
    (is (fs/regular-file? path))
    (is (= ["a"] (h/load-history path)))))

(deftest append-history!-appends-across-calls-test
  (let [path (tmp-path "history.txt")]
    (h/append-history! path "a" {})
    (h/append-history! path "b" {})
    (is (= ["a" "b"] (h/load-history path)))
    (is (= "a\nb\n" (slurp path)))))

(deftest append-history!-drops-blanks-and-duplicates-test
  (let [path (tmp-path "history.txt")]
    (h/append-history! path "a" {})
    (h/append-history! path "a" {})
    (h/append-history! path "  " {})
    (is (= ["a"] (h/load-history path)))
    (is (= "a\n" (slurp path)))))

(deftest append-history!-blank-line-creates-no-file-test
  (let [path (tmp-path "history.txt")]
    (is (= [] (h/append-history! path "   " {})))
    (is (not (fs/exists? path)))))

(deftest append-history!-caps-at-max-n-test
  (let [path (tmp-path "history.txt")]
    (h/append-history! path "a" {:max-n 2})
    (h/append-history! path "b" {:max-n 2})
    (h/append-history! path "c" {:max-n 2})
    (is (= ["b" "c"] (h/load-history path)))))

(deftest append-history!-writes-atomically-test
  (let [path (tmp-path "history.txt")]
    (h/append-history! path "a" {})
    (is (not-any? #(str/includes? % ".tmp.") (dir-entries)))))

(deftest append-history!-recovers-from-corrupt-file-test
  (let [path (tmp-path "history.txt")]
    (write-corrupt-bytes! path)
    (h/append-history! path "a" {})
    (is (= ["a"] (h/load-history path)))))

(deftest save-session!-writes-edn-test
  (let [path (tmp-path "session.edn")
        session {:defs [sample-def] :engine :native}]
    (is (= session (h/save-session! path session)))
    (is (fs/regular-file? path))
    (let [parsed (edn/read-string (slurp path))]
      (is (map? parsed))
      (is (= [sample-def] (:defs parsed)))
      (is (= :native (:engine parsed))))))

(deftest save-session!-drops-other-keys-test
  (let [path (tmp-path "session.edn")
        session {:defs [sample-def] :engine :vm :out "noise" :err "" :ok? true}]
    (is (= {:defs [sample-def] :engine :vm} (h/save-session! path session)))
    (is (= {:defs [sample-def] :engine :vm} (h/load-session path)))))

(deftest save-session!-creates-parent-dirs-test
  (let [path (tmp-path "nested/deep/session.edn")]
    (h/save-session! path {:defs [] :engine :vm})
    (is (fs/regular-file? path))
    (is (= {:defs [] :engine :vm} (h/load-session path)))))

(deftest save-session!-rejects-non-map-test
  (is (thrown? Exception (h/save-session! (tmp-path "session.edn") ["nope"])))
  (is (thrown? Exception (h/save-session! (tmp-path "session.edn") nil))))

(deftest load-session-missing-file-test
  (is (nil? (h/load-session (tmp-path "nope.edn"))))
  (is (nil? (h/load-session (tmp-path "no/such/dir/nope.edn")))))

(deftest load-session-corrupt-file-test
  (let [path (tmp-path "corrupt.edn")]
    (write-corrupt-bytes! path)
    (is (nil? (h/load-session path)))))

(deftest load-session-non-map-edn-test
  (let [path (tmp-path "vector.edn")]
    (spit path "[1 2 3]")
    (is (nil? (h/load-session path)))
    (spit path "")
    (is (nil? (h/load-session path)))))

(deftest load-session-normalizes-engine-test
  (let [path (tmp-path "session.edn")]
    (spit path "{:defs [\"x\"] :engine \"native\"}")
    (is (= {:defs ["x"] :engine :native} (h/load-session path)))
    (spit path "{:defs [\"x\"]}")
    (is (= {:defs ["x"] :engine nil} (h/load-session path)))))

(deftest load-session-keeps-only-defs-and-engine-test
  (let [path (tmp-path "session.edn")]
    (spit path "{:defs [\"x\"] :engine :vm :out \"noise\"}")
    (is (= {:defs ["x"] :engine :vm} (h/load-session path)))))

(deftest session-round-trips-with-blood-repl-test
  (let [path (tmp-path "session.edn")
        session (-> (br/new-session {:engine :native})
                    (br/add-def sample-def))]
    (h/save-session! path session)
    (let [loaded (h/load-session path)]
      (is (= [sample-def] (br/list-defs loaded)))
      (is (= :native (:engine loaded)))
      (is (= session loaded)))))

(deftest history-round-trips-through-disk-test
  (let [path (tmp-path "history.txt")]
    (h/append-history! path "a" {})
    (h/append-history! path "b" {})
    (h/append-history! path "b" {})
    (h/append-history! path "c" {})
    (is (= ["a" "b" "c"] (h/load-history path)))
    (is (= ["a" "b" "c"] (h/append-history! path "c" {})))))
