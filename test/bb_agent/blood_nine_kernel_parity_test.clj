(ns bb-agent.blood-nine-kernel-parity-test
  "Surface parity tests for the 4 new Tier-1 native Blood kernels
  (`blood-coords`, `blood-file-search`, `blood-usage-stats`, `blood-shell-lexer`)
  plus `blood-codegraph` across blood_doctor, blood_bench, blood_health_watch,
  and blood_chat."
  (:require [bb-agent.test-support :refer [live]]
            [babashka.fs :as fs]
            [bb-agent.blood-bench :as bench]
            [bb-agent.blood-chat :as chat]
            [bb-agent.blood-coords :as bcoords]
            [bb-agent.blood-doctor :as doctor]
            [bb-agent.blood-file-search :as bsearch]
            [bb-agent.blood-health-watch :as watch]
            [bb-agent.blood-shell-lexer :as blex]
            [bb-agent.blood-usage-stats :as bstats]
            [bb-agent.config :as config]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private missing-bin "/nonexistent/definitely-not-here/blood-kernel")

;; ---------------------------------------------------------------------------
;; 1. blood_doctor
;; ---------------------------------------------------------------------------

(deftest doctor-individual-kernel-opt-ins-append-probes
  (is (= 3 (count (doctor/default-probes {}))))
  (doseq [[flag expected-label]
          [[:include-codegraph? "blood-codegraph version"]
           [:include-coords? "blood-coords version"]
           [:include-file-search? "blood-file-search version"]
           [:include-usage-stats? "blood-usage-stats version"]
           [:include-shell-lexer? "blood-shell-lexer version"]]]
    (let [probes (doctor/default-probes {flag true})]
      (is (= 4 (count probes)) (str flag))
      (is (= expected-label (:label (last probes))) (str flag)))))

(deftest doctor-include-all-kernels-covers-all-nine-native-binaries
  (let [probes (doctor/default-probes {:include-all-kernels? true})
        labels (mapv :label probes)]
    (is (= 10 (count probes)))
    (is (= ["bloodbankai help"
            "bloodbankai presets"
            "bloodunison version"
            "blood-session-scan version"
            "blood-brain-search version"
            "blood-codegraph version"
            "blood-coords version"
            "blood-file-search version"
            "blood-usage-stats version"
            "blood-shell-lexer version"]
           labels))))

(deftest doctor-reports-missing-new-kernels-gracefully
  (let [rep (doctor/doctor! {:include-all-kernels? true
                             :bankai {:bin missing-bin}
                             :unison {:bin missing-bin}
                             :scan {:bin missing-bin}
                             :brain {:bin missing-bin}
                             :codegraph {:bin missing-bin}
                             :coords {:bin missing-bin}
                             :file-search {:bin missing-bin}
                             :usage-stats {:bin missing-bin}
                             :shell-lexer {:bin missing-bin}})]
    (is (= 10 (:total rep)))
    (is (= 10 (:missing rep)))
    (is (= 0 (:ok rep)))
    (is (every? #(= :missing (:status %)) (:checks rep)))
    (is (every? #(nil? (:latency-ms %)) (:checks rep)))))

(deftest doctor-live-probes-pass-for-installed-new-kernels
  (doseq [[avail? flag expected-label bin-name]
          [[(bcoords/available?) :include-coords? "blood-coords version" "blood-coords"]
           [(bsearch/available?) :include-file-search? "blood-file-search version" "blood-file-search"]
           [(bstats/available?) :include-usage-stats? "blood-usage-stats version" "blood-usage-stats"]
           [(blex/available?) :include-shell-lexer? "blood-shell-lexer version" "blood-shell-lexer"]]]
    (when avail?
      (testing (str "live doctor probe for " bin-name)
        (let [rep (doctor/doctor! {flag true})
              row (last (:checks rep))]
          (is (= 4 (:total rep)))
          (is (= expected-label (:label row)))
          (is (= :ok (:status row)))
          (is (number? (:latency-ms row)))
          (is (str/includes? (:detail row) bin-name)))))))

;; ---------------------------------------------------------------------------
;; 2. blood_bench
;; ---------------------------------------------------------------------------

(deftest bench-new-kernel-helpers-handle-missing-and-echo
  (doseq [[bench-fn label bin-key]
          [[bench/bench-codegraph! "blood-codegraph" :codegraph-bin]
           [bench/bench-coords! "blood-coords" :coords-bin]
           [bench/bench-file-search! "blood-file-search" :file-search-bin]
           [bench/bench-usage-stats! "blood-usage-stats" :usage-stats-bin]
           [bench/bench-shell-lexer! "blood-shell-lexer" :shell-lexer-bin]]]
    (testing (str label " missing binary")
      (let [r (bench-fn {bin-key missing-bin :n 1})]
        (is (= label (:label r)))
        (is (false? (:ok? r)))
        (is (= :binary-missing (:error r)))))
    (live (bench/available? "/bin/echo")
      (testing (str label " real process timing")
        (let [r (bench-fn {bin-key "/bin/echo" :n 2})]
          (is (= label (:label r)))
          (is (true? (:ok? r)))
          (is (= 2 (:samples (:stats r)))))))))

(deftest bench-compare-hybrid-all-kernels-produces-ten-rows
  (live (bench/available? "/bin/echo")
    (let [echo-bins {"theseus" {:bin "/bin/echo" :args ["v"]}
                     "bloodbankai" {:bin "/bin/echo" :args ["help"]}
                     "bloodunison" {:bin "/bin/echo" :args ["version"]}}
          rows (bench/compare-hybrid!
                {:n 1
                 :bins echo-bins
                 :include-all-kernels? true
                 :scan-bin "/bin/echo"
                 :brain-bin "/bin/echo"
                 :codegraph-bin "/bin/echo"
                 :coords-bin "/bin/echo"
                 :file-search-bin "/bin/echo"
                 :usage-stats-bin "/bin/echo"
                 :shell-lexer-bin "/bin/echo"})
          table (bench/format-comparison rows)]
      (is (= 10 (count rows)))
      (is (= ["theseus"
              "bloodbankai"
              "bloodunison"
              "blood-session-scan"
              "blood-brain-search"
              "blood-codegraph"
              "blood-coords"
              "blood-file-search"
              "blood-usage-stats"
              "blood-shell-lexer"]
             (mapv :label rows)))
      (is (every? :ok? rows))
      (doseq [k ["blood-coords" "blood-file-search" "blood-usage-stats" "blood-shell-lexer"]]
        (is (str/includes? table k))))))

;; ---------------------------------------------------------------------------
;; 3. blood_health_watch
;; ---------------------------------------------------------------------------

(deftest watch-check!-forwards-new-kernel-opt-ins-and-bins
  (let [dir (fs/create-temp-dir {:prefix "blood-watch-9k-"})
        path (str (fs/path dir "baseline.edn"))
        seen (atom nil)]
    (try
      (with-redefs [bench/compare-hybrid! (fn [opts] (reset! seen opts) [])]
        (watch/check! path {:n 2
                            :include-codegraph? true
                            :include-coords? true
                            :include-file-search? true
                            :include-usage-stats? true
                            :include-shell-lexer? true
                            :include-all-kernels? true
                            :codegraph-bin "/opt/cg"
                            :coords-bin "/opt/coords"
                            :file-search-bin "/opt/search"
                            :usage-stats-bin "/opt/stats"
                            :shell-lexer-bin "/opt/lex"}))
      (is (= 2 (:n @seen)))
      (is (true? (:include-codegraph? @seen)))
      (is (true? (:include-coords? @seen)))
      (is (true? (:include-file-search? @seen)))
      (is (true? (:include-usage-stats? @seen)))
      (is (true? (:include-shell-lexer? @seen)))
      (is (true? (:include-all-kernels? @seen)))
      (is (= "/opt/cg" (:codegraph-bin @seen)))
      (is (= "/opt/coords" (:coords-bin @seen)))
      (is (= "/opt/search" (:file-search-bin @seen)))
      (is (= "/opt/stats" (:usage-stats-bin @seen)))
      (is (= "/opt/lex" (:shell-lexer-bin @seen)))
      (finally
        (fs/delete-tree dir)))))

(deftest watch-check!-detects-regression-on-ten-row-all-kernel-baseline
  (live (bench/available? "/bin/echo")
    (let [dir (fs/create-temp-dir {:prefix "blood-watch-9k-live-"})
          path (str (fs/path dir "baseline.edn"))
          labels ["theseus" "bloodbankai" "bloodunison"
                  "blood-session-scan" "blood-brain-search" "blood-codegraph"
                  "blood-coords" "blood-file-search" "blood-usage-stats"
                  "blood-shell-lexer"]
          baseline (mapv (fn [l]
                           (let [p50 (if (= l "blood-coords") 0.001 100000.0)]
                             {:label l :bin l :ok? true
                              :stats {:samples 1 :min p50 :p50 p50 :p95 p50 :max p50 :mean p50}
                              :error nil}))
                         labels)]
      (try
        (watch/save-baseline! path baseline)
        (let [res (watch/check! path {:n 1
                                      :bins {"theseus" {:bin "/bin/echo" :args ["v"]}
                                             "bloodbankai" {:bin "/bin/echo" :args ["help"]}
                                             "bloodunison" {:bin "/bin/echo" :args ["version"]}}
                                      :include-all-kernels? true
                                      :scan-bin "/bin/echo"
                                      :brain-bin "/bin/echo"
                                      :codegraph-bin "/bin/echo"
                                      :coords-bin "/bin/echo"
                                      :file-search-bin "/bin/echo"
                                      :usage-stats-bin "/bin/echo"
                                      :shell-lexer-bin "/bin/echo"})]
          (is (= 10 (count (:current res))))
          (is (false? (:ok? res)))
          (is (= ["blood-coords"] (mapv :label (:regressions res)))))
        (finally
          (fs/delete-tree dir))))))

;; ---------------------------------------------------------------------------
;; 4. blood_chat
;; ---------------------------------------------------------------------------

(deftest chat-usage-and-help-document-all-four-new-subcommands
  (let [help (chat/handle-command! "/blood help" {})]
    (is (= (chat/usage-text) help))
    (is (str/includes? help "/blood coords"))
    (is (str/includes? help "/blood search <dir> <pattern>"))
    (is (str/includes? help "/blood stats"))
    (is (str/includes? help "/blood lex <cmd>"))))

(deftest chat-parse-command-handles-four-new-subcommands
  (testing "coords"
    (is (= {:command :coords :brain-dir nil :repo-root nil :args []}
           (chat/parse-command "/blood coords")))
    (is (= {:command :coords :brain-dir "/b" :repo-root "/r" :args []}
           (chat/parse-command "/blood COORDS /b /r")))
    (is (= {:command :coords :brain-dir "/b" :repo-root nil :args []}
           (chat/parse-command "/blood@theseus_bot coords /b"))))
  (testing "search preserves spaces in pattern"
    (is (= {:command :search :dir nil :pattern ""}
           (chat/parse-command "/blood search")))
    (is (= {:command :search :dir "src" :pattern ""}
           (chat/parse-command "/blood search src")))
    (is (= {:command :search :dir "src" :pattern "defn parse-command"}
           (chat/parse-command "/blood search src defn parse-command"))))
  (testing "stats"
    (is (= {:command :stats :path nil :args []}
           (chat/parse-command "/blood stats")))
    (is (= {:command :stats :path "/tmp/usage.edn" :args []}
           (chat/parse-command "/blood STATS /tmp/usage.edn"))))
  (testing "lex preserves whole command string"
    (is (= {:command :lex :cmd ""}
           (chat/parse-command "/blood lex")))
    (is (= {:command :lex :cmd "git status | wc -l"}
           (chat/parse-command "/blood lex git status | wc -l")))))

(deftest chat-coords-delegates-and-handles-defaults
  (let [seen (atom nil)
        out (with-redefs [config/home (constantly "/fake/home")
                          bcoords/audit! (fn [b r o]
                                           (reset! seen [b r o])
                                           {:ok? true :engine :blood
                                            :data {:files_scanned 2 :refs_checked 5
                                                   :ok_count 5 :unsupported_count 0
                                                   :unsupported []}})]
              (chat/handle-command! "/blood coords" {}))]
    (is (= "/fake/home/brain" (nth @seen 0)))
    (is (= (System/getProperty "user.dir") (nth @seen 1)))
    (is (str/includes? out "blood-coords [blood]: scanned 2 files")))
  (let [seen (atom nil)]
    (with-redefs [bcoords/audit! (fn [b r o]
                                   (reset! seen [b r o])
                                   {:ok? true :engine :babashka
                                    :data {:files_scanned 0 :refs_checked 0
                                           :ok_count 0 :unsupported_count 0
                                           :unsupported []}})]
      (chat/handle-command! "/blood coords /custom/brain /custom/repo"
                            {:coords {:timeout-ms 1000}}))
    (is (= ["/custom/brain" "/custom/repo" {:timeout-ms 1000}] @seen))))

(deftest chat-search-delegates-and-guards-missing-args
  (let [called (atom false)
        out (with-redefs [bsearch/search! (fn [& _] (reset! called true) {})]
              (chat/handle-command! "/blood search src" {}))]
    (is (false? @called))
    (is (str/includes? out "Usage: /blood search <dir> <pattern>")))
  (let [seen (atom nil)
        out (with-redefs [bsearch/search! (fn [dir pat opts]
                                            (reset! seen [dir pat opts])
                                            {:ok? true :engine :blood
                                             :data {:files_scanned 4 :total_matches 1
                                                    :truncated false
                                                    :matches [{:path "src/a.clj" :line 3
                                                               :col 1 :text "hello world"}]}})]
              (chat/handle-command! "/blood search src hello world" {:search-limit 15}))]
    (is (= ["src" "hello world" {:limit 15}] @seen))
    (is (str/includes? out "blood-file-search [blood]: scanned 4 files, 1 matches"))
    (is (str/includes? out "src/a.clj:3:1: hello world"))))

(deftest chat-stats-delegates-and-handles-defaults
  (let [seen (atom nil)
        out (with-redefs [config/home (constantly "/fake/home")
                          bstats/aggregate! (fn [p o]
                                              (reset! seen [p o])
                                              {:ok? true :engine :blood
                                               :data {:records 3 :turn_records 2 :tool_records 1
                                                      :bytes_scanned 256
                                                      :total_input_tokens 100 :total_output_tokens 50
                                                      :total_cache_read_tokens 0 :total_cache_write_tokens 0
                                                      :total_tokens 150 :total_cost_usd 0.0123
                                                      :total_elapsed_ms 42 :by_provider {:anthropic {}}
                                                      :by_model {:claude {}}}})]
              (chat/handle-command! "/blood stats" {}))]
    (is (= ["/fake/home/state/usage.edn" {}] @seen))
    (is (str/includes? out "blood-usage-stats [blood]: 3 records")))
  (let [seen (atom nil)]
    (with-redefs [bstats/aggregate! (fn [p o]
                                      (reset! seen [p o])
                                      {:ok? false :engine :babashka :error :not-found :err "nope"})]
      (let [out (chat/handle-command! "/blood stats /tmp/u.edn" {:stats {:no-fallback? true}})]
        (is (= ["/tmp/u.edn" {:no-fallback? true}] @seen))
        (is (str/includes? out "failed"))))))

(deftest chat-lex-delegates-guards-blank-and-survives-throws
  (let [called (atom false)
        out (with-redefs [blex/lex! (fn [& _] (reset! called true) {})]
              (chat/handle-command! "/blood lex" {}))]
    (is (false? @called))
    (is (str/includes? out "Usage: /blood lex <cmd>")))
  (let [seen (atom nil)
        out (with-redefs [blex/lex! (fn [cmd o]
                                      (reset! seen [cmd o])
                                      {:ok? true :engine :blood
                                       :data {:tokens [{:kind "word" :value "git"}]
                                              :segment_count 2 :has_pipe true
                                              :has_redirect false :has_subshell false
                                              :has_background false :unterminated_quote false}})]
              (chat/handle-command! "/blood lex git status | wc -l" {}))]
    (is (= ["git status | wc -l" {}] @seen))
    (is (str/includes? out "blood-shell-lexer [blood]: 1 tokens, 2 segments"))
    (is (str/includes? out "pipe=true")))
  (let [out (with-redefs [blex/lex! (fn [& _] (throw (ex-info "lex exploded" {})))]
              (chat/handle-command! "/blood lex ls" {}))]
    (is (str/includes? out "blood lex failed"))
    (is (str/includes? out "lex exploded"))))
