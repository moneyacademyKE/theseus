(ns bb-agent.blood-session-search-test
  (:require [babashka.fs :as fs]
            [bb-agent.blood-session-search :as bss]
            [bb-agent.session-search :as ss]
            [bb-agent.test-support :refer [live]]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest resolve-bin-precedence-and-provenance
  (testing ":bin opt overrides env and default"
    (let [info (bss/resolve-info {:bin "/custom/blood-session-search"}
                                 {bss/bin-env-var "/env/blood-session-search"})]
      (is (= "/custom/blood-session-search" (:bin info)))
      (is (= :opt (:source info)))
      (is (true? (:overridden? info)))))
  (testing "env var overrides default when :bin opt absent"
    (let [info (bss/resolve-info {} {bss/bin-env-var "/env/blood-session-search"})]
      (is (= "/env/blood-session-search" (:bin info)))
      (is (= :env (:source info)))
      (is (true? (:overridden? info)))))
  (testing "falls back to ~/.local/bin/blood-session-search"
    (let [info (bss/resolve-info {} {})]
      (is (str/ends-with? (:bin info) "/.local/bin/blood-session-search"))
      (is (= :default (:source info)))
      (is (false? (:overridden? info))))))

(deftest resolve-lib-precedence-test
  (is (= "/opt/custom.dylib"
         (bss/resolve-lib {:lib "/opt/custom.dylib"} {bss/lib-env-var "/opt/env.dylib"})))
  (is (= "/opt/env.dylib"
         (bss/resolve-lib {:lib "  "} {bss/lib-env-var "/opt/env.dylib"})))
  (is (= bss/default-lib
         (bss/resolve-lib {} {bss/lib-env-var "  "})))
  (is (false? (bss/ffi-available? {:lib "/nonexistent/libblood_session_search.dylib"})))
  (is (boolean? (bss/ffi-available?))))

(deftest missing-binary-returns-structured-error-and-session-search-falls-back
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-bss-miss-"}))
        missing "/nonexistent/path/blood-session-search"]
    (try
      (spit (str (fs/path dir "cli-1.edn"))
            (pr-str [{:user/input "Fallback deployment check"
                      :assistant/final "All green."}]))
      (testing "adapter reports :binary-missing cleanly"
        (is (false? (bss/available? {:bin missing})))
        (let [r (bss/search! dir "deployment" {:bin missing})]
          (is (false? (:ok? r)))
          (is (= :cli (:transport r)))
          (is (= :binary-missing (:error r)))
          (is (= missing (:bin r)))))
      (testing "session-search transparently falls back to pure Babashka when binary absent"
        (let [r (ss/search-sessions "deployment" {:sessions-dir dir
                                                  :include-archive? false
                                                  :blood-opts {:bin missing}})]
          (is (= 1 (:count r)))
          (is (= "cli-1" (:session/id (first (:hits r)))))))
      (finally
        (fs/delete-tree dir)))))

(deftest native-blood-search-parity-and-secret-redaction
  (is (bss/available?) "Expected /Users/moe/.local/bin/blood-session-search to be installed")
  (live (bss/available?)
    (let [dir (str (fs/create-temp-dir {:prefix "theseus-bss-parity-"}))]
      (try
        (spit (str (fs/path dir "tg-alpha.edn"))
              (pr-str [{:user/input "Deploy release with sk-1234567890abcdefghij123456 and ghp_abcdefghijklmnopqrstuvwxyz1234"
                        :assistant/final "Deployment ok with xoxb-1234567890-abcdef123"}]))
        (spit (str (fs/path dir "cli-beta.edn"))
              (pr-str [{:user/input "Run deploy check bot12345678:AAH1234567890abcdefghijklmno AIzaSyD1234567890abcdefghijklmnopqrstuv"
                        :assistant/final "Deploy finished."}]))
        (spit (str (fs/path dir ".hidden.edn"))
              (pr-str [{:user/input "hidden deploy"}]))
        (spit (str (fs/path dir "corrupt-gamma.edn"))
              "{broken deploy edn")
        (spit (str (fs/path dir "notes.txt"))
              "plain text deploy file")

        (testing "direct blood-session-search! finds ranked hits and redacts all secret classes"
          (let [r (bss/search! dir "deploy" {:limit 10})]
            (is (true? (:ok? r)))
            (is (= :blood (:engine r)))
            (is (= 3 (count (:hits r))))
            (is (every? #(string? (:session %)) (:hits r)))
            (is (every? #(pos? (:score %)) (:hits r)))
            (doseq [h (:hits r)
                    secret ["sk-1234567890" "ghp_abcdefghij" "xoxb-1234567890"
                            "bot12345678:" "AIzaSyD123456"]]
              (is (not (str/includes? (:snippet h) secret))
                  (str "Leaked secret " secret " in " (:snippet h))))))

        (testing "--session and --limit filter native results"
          (let [r1 (bss/search! dir "deploy" {:session "cli-beta"})
                r2 (bss/search! dir "deploy" {:limit 1})]
            (is (true? (:ok? r1)))
            (is (= ["cli-beta"] (mapv :session (:hits r1))))
            (is (true? (:ok? r2)))
            (is (= 1 (count (:hits r2))))))

        (testing "session-search fast-path matches pure Babashka parity"
          (let [blood-res (ss/search-sessions "deploy" {:sessions-dir dir
                                                        :include-archive? false
                                                        :use-blood? true})
                bb-res (ss/search-sessions "deploy" {:sessions-dir dir
                                                     :include-archive? false
                                                     :use-blood? false})]
            (is (= (:count bb-res) (:count blood-res)))
            (is (= (:skipped-corrupt bb-res) (:skipped-corrupt blood-res)))
            (is (= (set (map (juxt :session/id :turn/index :role) (:hits bb-res)))
                   (set (map (juxt :session/id :turn/index :role) (:hits blood-res)))))))
        (finally
          (fs/delete-tree dir))))))

(deftest ffi-transport-parity-overflow-and-speedup-test
  (is (bss/ffi-available?) "expected libblood_session_search.dylib to be installed")
  (live (and (bss/ffi-available?) (bss/available?))
    (let [dir (str (fs/create-temp-dir {:prefix "theseus-bss-ffi-"}))]
      (try
        (spit (str (fs/path dir "tg-alpha.edn"))
              (pr-str [{:user/input "Deploy release with sk-1234567890abcdefghij123456"
                        :assistant/final "Deployment ok and deploy verified."}]))
        (spit (str (fs/path dir "cli-beta.edn"))
              (pr-str [{:user/input "Run deploy check"
                        :assistant/final "Deploy finished."}]))
        (spit (str (fs/path dir "tg-gamma.edn"))
              (pr-str [{:user/input "Another deploy run"
                        :assistant/final "Done."}]))

        (testing "default search! uses :transport :ffi and :no-ffi? true uses :transport :cli"
          (let [ffi-r (bss/search! dir "deploy")
                cli-r (bss/search! dir "deploy" {:no-ffi? true})]
            (is (true? (:ok? ffi-r)))
            (is (= :blood (:engine ffi-r)))
            (is (= :ffi (:transport ffi-r)))
            (is (true? (:ok? cli-r)))
            (is (= :blood (:engine cli-r)))
            (is (= :cli (:transport cli-r)))
            (is (= (:hits ffi-r) (:hits cli-r)))))

        (testing "FFI matches CLI across filters, sort, and overflow retry (:capacity 16)"
          (doseq [opts [{:capacity 16}
                        {:limit 1}
                        {:session "cli-beta"}
                        {:prefix "tg-"}
                        {:sort :mtime}
                        {:limit 2 :prefix "tg-" :sort :mtime :capacity 16}]]
            (let [ffi-r (bss/search! dir "deploy" opts)
                  cli-r (bss/search! dir "deploy" (assoc opts :no-ffi? true))]
              (is (true? (:ok? ffi-r)) (str "FFI failed for opts=" opts))
              (is (= :ffi (:transport ffi-r)))
              (is (true? (:ok? cli-r)) (str "CLI failed for opts=" opts))
              (is (= :cli (:transport cli-r)))
              (is (= (:hits ffi-r) (:hits cli-r)) (str "Parity mismatch for opts=" opts)))))

        (testing "FFI handles missing dir with :not-found"
          (let [r (bss/search! "/nonexistent/blood-session-search-dir" "deploy")]
            (is (false? (:ok? r)))
            (is (= :blood (:engine r)))
            (is (= :ffi (:transport r)))
            (is (= :not-found (:error r)))))

        (testing "FFI is at least 20x faster than CLI per call"
          ;; Warm up dylib loading and OS page caches
          (is (true? (:ok? (bss/search! dir "deploy"))))
          (is (true? (:ok? (bss/search! dir "deploy" {:no-ffi? true}))))
          (let [ffi-iters 50
                cli-iters 10
                t0 (System/nanoTime)
                _ (dotimes [_ ffi-iters] (bss/search! dir "deploy"))
                ffi-ns (/ (double (- (System/nanoTime) t0)) ffi-iters)
                t1 (System/nanoTime)
                _ (dotimes [_ cli-iters] (bss/search! dir "deploy" {:no-ffi? true}))
                cli-ns (/ (double (- (System/nanoTime) t1)) cli-iters)
                speedup (/ cli-ns (max 1.0 ffi-ns))]
            (is (>= speedup 20.0)
                (format "expected >=20x FFI speedup over CLI, got %.1fx (ffi=%.3fms cli=%.3fms)"
                        speedup (/ ffi-ns 1e6) (/ cli-ns 1e6)))))
        (finally
          (fs/delete-tree dir))))))
