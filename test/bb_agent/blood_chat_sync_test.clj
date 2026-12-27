(ns bb-agent.blood-chat-sync-test
  "Unit tests for the `/blood sync` chat surface.

  Parsing is tested purely; the sync delegate is reached through with-redefs
  so no test ever shells out to a real binary or mutates a real task store."
  (:require [bb-agent.blood-bankai-sync :as sync]
            [bb-agent.blood-chat :as chat]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

;; ---------------------------------------------------------------------------
;; Fakes: the delegate is reached through a redefined var, never a binary.
;; ---------------------------------------------------------------------------

(defn- sync-says
  "Run the handler with a fake sync!; returns [text beads opts]."
  [result text opts]
  (let [seen (atom nil)]
    (with-redefs [sync/sync! (fn [beads o]
                               (reset! seen [beads o])
                               result)]
      [(chat/handle-command! text opts) (first @seen) (second @seen)])))

;; ---------------------------------------------------------------------------
;; parse-command: pure
;; ---------------------------------------------------------------------------

(deftest parse-command-reads-the-sync-subcommand
  (testing "a bare sync is a dry run"
    (is (= {:command :sync :apply? false :args []}
           (chat/parse-command "/blood sync"))))
  (testing "--apply flips the dry run off"
    (is (= {:command :sync :apply? true :args []}
           (chat/parse-command "/blood sync --apply"))))
  (testing "the flag is case-insensitive and the rest stays as args"
    (is (= {:command :sync :apply? true :args ["one" "two"]}
           (chat/parse-command "/blood sync --APPLY one two"))))
  (testing "sync is not confused with a near-miss subcommand"
    (is (= :unknown (:command (chat/parse-command "/blood syncx"))))
    (is (= :unknown (:command (chat/parse-command "/blood sync-ish")))))
  (testing "a @bot suffix does not change the parse"
    (is (= {:command :sync :apply? true :args []}
           (chat/parse-command "/blood@theseus_bot sync --apply")))))

(deftest usage-text-lists-the-sync-subcommand
  (let [usage (chat/usage-text)]
    (is (str/includes? usage "/blood sync"))
    (is (str/includes? usage "--apply"))))

;; ---------------------------------------------------------------------------
;; handle-command!: sync
;; ---------------------------------------------------------------------------

(deftest sync-defaults-to-a-dry-run
  (let [[out beads opts] (sync-says {:ok? true :created []
                                     :skipped [{:bead-id "b-1" :title "already there"}]
                                     :dry-run? true :error nil
                                     :planned [{:bead-id "b-2" :title "new"}]}
                                    "/blood sync"
                                    {:beads [{:id "b-2" :title "new"}]})]
    (is (true? (:dry-run? opts)))
    (is (= [{:id "b-2" :title "new"}] beads))
    (is (str/includes? out "Dry run"))
    (is (str/includes? out "1 task to create"))
    (is (str/includes? out "0 tasks created"))
    (is (str/includes? out "1 task skipped"))
    (is (str/includes? out "--apply"))))

(deftest sync-apply-creates-instead-of-planning
  (let [[out beads opts] (sync-says {:ok? true :created [{:id "t-1"}]
                                     :skipped [] :dry-run? false :error nil
                                     :planned [{:bead-id "b-1"}]}
                                    "/blood sync --apply"
                                    {:beads [{:id "b-1" :title "new"}]})]
    (is (false? (:dry-run? opts)))
    (is (= [{:id "b-1" :title "new"}] beads))
    (is (str/includes? out "Applied"))
    (is (str/includes? out "1 task created"))
    (is (str/includes? out "1 task to create"))
    (is (str/includes? out "0 tasks skipped"))
    (is (not (str/includes? out "Dry run")))))

(deftest sync-summary-always-carries-the-three-counts
  (testing "a dry run reports to create, created and skipped"
    (let [[out _] (sync-says {:ok? true :created [] :skipped []
                               :dry-run? true :error nil
                               :planned [{:bead-id "b-1"}]}
                              "/blood sync" {:beads [{:id "b-1"}]})]
      (is (str/includes? out "to create"))
      (is (str/includes? out "created"))
      (is (str/includes? out "skipped"))))
  (testing "an applied run reports the same three counts"
    (let [[out _] (sync-says {:ok? true :created [{:id "t-1"}] :skipped []
                               :dry-run? false :error nil
                               :planned [{:bead-id "b-1"}]}
                              "/blood sync --apply" {:beads [{:id "b-1"}]})]
      (is (str/includes? out "to create"))
      (is (str/includes? out "created"))
      (is (str/includes? out "skipped")))))

(deftest sync-without-beads-syncs-nothing
  (let [[_ beads opts] (sync-says {:ok? true :created [] :skipped []
                                    :dry-run? true :error nil :planned []}
                                   "/blood sync" {})]
    (is (= [] beads))
    (is (true? (:dry-run? opts)))))

(deftest sync-missing-binary-is-a-graceful-sentence
  (let [[out _] (sync-says {:ok? false :created [] :skipped [] :dry-run? true
                             :error :binary-missing :planned []}
                            "/blood sync --apply" {})]
    (is (str/includes? out "not found"))
    (is (not (str/includes? out "Exception")))
    (is (not (str/includes? out "nil")))))

(deftest sync-reports-a-failed-list-gracefully
  (let [[out _] (sync-says {:ok? false :created [] :skipped [] :dry-run? true
                             :error :list-failed :planned []}
                            "/blood sync" {})]
    (is (str/includes? out "existing task store"))
    (is (not (str/includes? out "Exception")))))

(deftest sync-reports-a-partial-create
  (let [[out _] (sync-says {:ok? false :created [{:id "t-1"}] :skipped []
                             :dry-run? false :error :create-failed
                             :planned [{:bead-id "b-1"} {:bead-id "b-2"}]}
                            "/blood sync --apply" {})]
    (is (str/includes? out "1 of 2 created"))
    (is (str/includes? out "1 failed"))))

(deftest sync-survives-a-throwing-delegate
  (let [out (with-redefs [sync/sync! (fn [_ _] (throw (ex-info "boom" {})))]
              (chat/handle-command! "/blood sync --apply" {}))]
    (is (str/includes? out "boom"))))
