(ns bb-agent.blood-db-ffi-test
  (:require [babashka.fs :as fs]
            [bb-agent.blood-db-ffi :as bdb-ffi]
            [bb-agent.test-support :as sup]
            [cheshire.core :as json]
            [clojure.test :refer [deftest is testing]]))

(deftest resolve-lib-precedence-test
  (is (= "/custom/libblooddb.dylib"
         (bdb-ffi/resolve-lib {:lib "/custom/libblooddb.dylib"}
                              {"BLOODDB_LIB" "/env/libblooddb.dylib"})))
  (is (= "/env/libblooddb.dylib"
         (bdb-ffi/resolve-lib {} {"BLOODDB_LIB" "/env/libblooddb.dylib"})))
  (is (= bdb-ffi/default-lib
         (bdb-ffi/resolve-lib {} {})))
  (is (= bdb-ffi/default-lib
         (bdb-ffi/resolve-lib {:lib "   "} {"BLOODDB_LIB" ""})))
  (is (false? (bdb-ffi/available? {:lib "/nonexistent/libblooddb.dylib"}))))

(deftest fallback-to-cli-when-lib-missing-test
  (let [res (bdb-ffi/exec! ["verify" "/tmp/nope.bdb"]
                           {:lib "/nonexistent/libblooddb.dylib"
                            :bin "/nonexistent/blooddb-missing"})]
    (is (= :cli (:engine res)))
    (is (false? (:ok? res)))
    (is (= :binary-missing (:error res))))
  (let [sess (bdb-ffi/open-session! "/tmp/nope.bdb"
                                    {:lib "/nonexistent/libblooddb.dylib"})]
    (is (false? (:ok? sess)))
    (is (= :lib-missing (:error sess)))
    (is (= :ffi (:engine sess)))))

(deftest live-ffi-session-crud-context-verify-test
  (sup/live (bdb-ffi/available?)
    (let [dir (fs/create-temp-dir {:prefix "theseus-bdb-ffi-test-"})
          db (str (fs/path dir "ffi.bdb"))]
      (try
        (testing "one-shot exec! initializes db over native FFI"
          (let [init-res (bdb-ffi/exec! ["init" db "--format" "v2" "--memory"])]
            (is (:ok? init-res))
            (is (= :ffi (:engine init-res)))
            (is (= 0 (get-in init-res [:data :latest_rev])))))

        (testing "persistent session: put, get, buffer growth, context, verify, handle reuse"
          (let [sess (bdb-ffi/open-session! db {:lock-timeout-ms 5000})]
            (is (:ok? sess))
            (is (= :ffi (:engine sess)))
            (is (pos? (:handle sess)))
            (try
              (let [doc {:title "Rich Hickey" :text "simplicity is prerequisite for reliability"}
                    put-res (bdb-ffi/exec-session!
                             sess
                             ["put" db "doc/1" "--type" "json" "--stdin"]
                             {:in (json/generate-string doc)})
                    get-res (bdb-ffi/exec-session! sess ["get" db "doc/1" "--raw"])
                    grow-res (bdb-ffi/exec-session! sess ["get" db "doc/1" "--raw"] {:capacity 8})
                    ctx-res (bdb-ffi/exec-session!
                             sess
                             ["context" db "--text" "simplicity" "--limit" "5"])
                    ver-res (bdb-ffi/exec-session! sess ["verify" db])]
                (doseq [r [put-res get-res grow-res ctx-res ver-res]]
                  (is (:ok? r))
                  (is (= :ffi (:engine r)))
                  (is (= (:handle sess) (:handle r))))
                (is (= "Rich Hickey" (get-in get-res [:data :title])))
                (is (= doc (:data grow-res)))
                (is (= "doc/1" (get-in ctx-res [:data :seeds 0 :id])))
                (is (true? (get-in ver-res [:data :ok]))))
              (finally
                (let [c1 (bdb-ffi/close-session! sess)
                      c2 (bdb-ffi/close-session! sess)
                      after (bdb-ffi/exec-session! sess ["verify" db])]
                  (is (:ok? c1))
                  (is (:ok? c2))
                  (is (false? (:ok? after)))
                  (is (= :session-closed (:error after))))))))

        (testing "with-session helper and 10x repeated get benchmark sanity"
          (bdb-ffi/with-session
           db
           (fn [sess]
             (is (:ok? sess))
             (let [t0 (System/nanoTime)
                   results (mapv (fn [_] (bdb-ffi/exec-session! sess ["get" db "doc/1" "--raw"]))
                                 (range 10))
                   elapsed-ms (/ (- (System/nanoTime) t0) 1e6)
                   errors (count (remove :ok? results))]
               (is (= 0 errors))
               (is (every? #(= :ffi (:engine %)) results))
               (is (every? #(= (:handle sess) (:handle %)) results))
               (is (every? #(= "Rich Hickey" (get-in % [:data :title])) results))
               (println (format "BloodDB FFI 10x get over persistent handle: %.2f ms total (%.3f ms/call)"
                                elapsed-ms (/ elapsed-ms 10.0)))))))
        (finally
          (fs/delete-tree dir))))))
