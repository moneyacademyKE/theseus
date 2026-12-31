(ns bb-agent.blood-session-search-test
  (:require [babashka.fs :as fs]
            [bb-agent.blood-session-search :as bss]
            [bb-agent.session-search :as ss]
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
  (if-not (bss/available?)
    (is false "Expected /Users/moe/.local/bin/blood-session-search to be installed")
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
