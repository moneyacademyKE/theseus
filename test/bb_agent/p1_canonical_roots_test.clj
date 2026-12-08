(ns bb-agent.p1-canonical-roots-test
  "Canonical roots + nearest-match (audit P1-4): the prompt names the checkout
   and the data home, and a path miss returns the nearest real candidate instead
   of a bare 'not found'."
  (:require [babashka.fs :as fs]
            [bb-agent.canonical-roots :as roots]
            [bb-agent.config :as config]
            [bb-agent.tool :as tool]
            [bb-agent.tool.path :as path-tool]
            [bb-agent.tool.telegram :as tg]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- canon [p]
  (try (str (fs/canonicalize (fs/path (str p))))
       (catch Exception _ (str p))))

(defn- with-fake-home
  "A data home with a same-named checkout inside it — Theseus' real shape."
  [f]
  (let [tmp (fs/create-temp-dir {:prefix "theseus-roots-"})
        home (fs/path tmp "datahome")
        repo (fs/path home "datahome")]
    (fs/create-dirs (fs/path repo "src" "pkg"))
    (fs/create-dirs (fs/path home "brain"))
    (fs/create-dirs (fs/path repo ".git"))
    (spit (str (fs/path repo "src" "pkg" "real.clj")) "(ns pkg.real)\n")
    (try
      (with-redefs [config/home (fn [] home)]
        (f home repo))
      (finally
        (fs/delete-tree tmp)))))

(deftest roots-block-names-checkout-and-data-home-test
  (with-fake-home
    (fn [home repo]
      (let [block (roots/roots-block (str repo))]
        (testing "the block states both roots so they cannot be confused"
          (is (str/includes? block "CANONICAL ROOTS"))
          (is (str/includes? block (str repo)))
          (is (str/includes? block (str home)))
          (is (str/includes? block "NOT a checkout")))))))

(deftest roots-block-is-silent-when-there-is-nothing-to-confuse-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-roots-same-"})]
    (try
      (fs/create-dirs (fs/path tmp ".git"))
      (with-redefs [config/home (fn [] tmp)]
        (is (nil? (roots/roots-block (str tmp)))
            "same directory for data home and checkout means no warning is needed"))
      (finally (fs/delete-tree tmp)))))

(deftest nearest-candidate-corrects-the-data-home-trap-test
  (with-fake-home
    (fn [home repo]
      (testing "~/datahome/src/pkg/real.clj resolves to the checkout copy"
        (let [wrong (str (fs/path home "src" "pkg" "real.clj"))
              found (roots/nearest-candidates wrong)]
          (is (= [(canon (fs/path repo "src" "pkg" "real.clj"))] found)))))))

(deftest nearest-candidate-corrects-a-typo-in-the-basename-test
  (with-fake-home
    (fn [_home repo]
      (let [typo (str (fs/path repo "src" "pkg" "real.cljj"))
            found (roots/nearest-candidates typo)]
        (is (some #(str/ends-with? % "real.clj") found))))))

(deftest nearest-candidate-costs-nothing-for-an-existing-path-test
  (with-fake-home
    (fn [_home repo]
      (is (nil? (roots/nearest-candidates (str (fs/path repo "src" "pkg" "real.clj"))))))))

(deftest read-file-miss-carries-the-candidate-test
  (with-fake-home
    (fn [home repo]
      (let [cfg {:session/id "roots-test" :cwd (str repo)
                 :approval/mode :auto-all :repl/enforce false}
            wrong (str (fs/path home "src" "pkg" "real.clj"))
            r (tool/handle-tool-request {:tool/name "read_file"
                                         :tool/args {:path wrong}} cfg)]
        (testing "the error names the real file, so the next call is correct"
          (is (= :error (:status r)))
          (is (str/includes? (str (:error/message r)) "Did you mean"))
          (is (= [(canon (fs/path repo "src" "pkg" "real.clj"))] (:candidates r))))))))

(deftest read-file-on-a-real-file-still-works-test
  (with-fake-home
    (fn [_home repo]
      (let [cfg {:session/id "roots-test" :cwd (str repo)
                 :approval/mode :auto-all :repl/enforce false}
            r (tool/handle-tool-request {:tool/name "read_file"
                                         :tool/args {:path (str (fs/path repo "src" "pkg" "real.clj"))}} cfg)]
        (is (= :ok (:status r)))
        (is (str/includes? (str (:content r)) "ns pkg.real"))))))

(deftest channel-tool-refusal-names-the-alternative-test
  (testing "a turn with no channel binding is told what to do instead of only refused"
    (let [r (tg/send-file {:path "/tmp/report.md"})]
      (is (= :error (:status r)))
      (is (= "write_file" (:alternative r)))
      (is (str/includes? (str (:error/message r)) "write_file")))))

;; ---------------------------------------------------------------------------
;; The hint must never hang (found 2026-12-08 while probing a wrong-home path):
;; macOS mounts /home and /net with autofs, and `fs/list-dir "/home"` never
;; returned inside 12s. `nearest-candidates` runs on EVERY file-not-found, so a
;; listing there turned a typo into a 120s dead turn.
;; ---------------------------------------------------------------------------

(deftest nearest-candidate-never-hangs-on-an-autofs-root-test
  (testing "a path under /home returns promptly instead of blocking on the automounter"
    (let [t0 (System/currentTimeMillis)
          r (roots/nearest-candidates "/home/oai/theseus")
          elapsed (- (System/currentTimeMillis) t0)]
      ;; Was `(is (nil? r))` when nothing under /home could be repaired. Now the
      ;; invented root is dropped and the remainder re-rooted, so a real hint is
      ;; the better answer — the timing is what this test actually guarantees.
      (is (every? #(fs/exists? %) r) "any hint must name a path that exists")
      (is (< elapsed 5000)
          (str "a path hint must not enumerate an autofs root (took " elapsed "ms)")))))

(deftest invented-home-is-rerooted-onto-the-real-home-test
  (testing "the four usernames the model invented all resolve to the real tree"
    (doseq [p ["/Users/design/theseus/src/bb_agent/repl.clj"
               "/Users/moyi/theseus/src/bb_agent/repl.clj"
               "/Users/mohammed/theseus/src/bb_agent/repl.clj"
               "/home/oai/theseus/src/bb_agent/repl.clj"]]
      (let [c (roots/nearest-candidates p)]
        (is (seq c) (str "no candidate for " p))
        (is (every? #(fs/exists? %) c))
        (is (some #(str/ends-with? % "repl.clj") c)
            (str "candidate should keep the requested file: " (pr-str c)))))))

(deftest invented-home-does-not-shadow-a-real-path-test
  (testing "a path that already exists gets no hint at all"
    (let [real (str (fs/path (config/home) "theseus" "src" "bb_agent" "repl.clj"))]
      (is (fs/exists? real) "precondition: the checkout path is real")
      (is (nil? (roots/nearest-candidates real))))))

(deftest invented-home-hint-reaches-the-error-message-test
  (testing "a miss on an invented home names the correction in one call"
    (let [e (path-tool/not-found-error "read_file"
                                       "/home/oai/theseus/src/bb_agent/repl.clj")]
      (is (str/includes? (str (:error/message e)) "Did you mean"))
      (is (seq (:candidates e))))))

(deftest nearest-candidate-never-hangs-on-a-net-path-test
  (let [t0 (System/currentTimeMillis)
        r (roots/nearest-candidates "/net/somewhere/theseus/src")]
    (is (nil? r))
    (is (< (- (System/currentTimeMillis) t0) 5000))))
