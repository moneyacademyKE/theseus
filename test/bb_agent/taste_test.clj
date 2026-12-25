(ns bb-agent.taste-test
  (:require [babashka.fs :as fs]
            [bb-agent.autonomy-wiring :as wiring]
            [bb-agent.config :as config]
            [bb-agent.taste :as taste]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-tmp-home [f]
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-taste-test-"}))]
    (try
      (with-redefs [config/home (constantly tmp)]
        (f tmp))
      (finally
        (fs/delete-tree tmp)))))

(deftest scoped-rubric-grades-only-eligible-preferences
  (with-tmp-home
    (fn [_]
      (let [tool (get (wiring/tool-handlers) "taste_profile")
            score #(tool (merge {:action "score" :text "hype and slang"} %))
            release (taste/record! {:rule "Avoid hype in release notes"
                                    :avoid-terms ["hype"] :require-terms ["release notes"]
                                    :exclude-terms ["quotation"] :pinned? true})
            incident (taste/record! {:rule "Avoid slang in incident reports" :domain :prose
                                     :avoid-terms ["slang"] :recall-terms ["incident report"]})]
        (doseq [[query ids terms] [["Draft release notes" [(:id release)] ["hype"]]
                                  ["Draft release notes with quotation" [] []]
                                  ["Draft incident report" [(:id incident)] ["slang"]]
                                  ["Draft onboarding guide" [] []]]]
          (testing query
            (let [report (:result (score {:query query}))]
              (is (= ids (mapv :rule-id (:eligible report))))
              (is (= (count ids) (:checked-rules report)))
              (is (= terms (mapv :term (:violations report))))
              (is (= (when (seq ids) false) (:passed? report)))
              (is (= (boolean (seq ids)) (number? (:score report))))
              (is (= (:selected (tool {:action "pack" :query query})) (:eligible report))))))
        (testing "prompt budget does not hide an eligible rule from grading"
          (is (nil? (taste/pack-context "Draft incident report" {:budget-chars 1})))
          (is (= 1 (get-in (score {:query "Draft incident report"}) [:result :checked-rules]))))
        (is (true? (get-in (score {:query "Draft release notes" :text "slang"}) [:result :passed?])))
        (is (nil? (get-in (score {:query "Draft incident report" :domain "code"}) [:result :score])))
        (is (= :error (:status (score {:query " "}))))
        (is (= ["hype" "slang"] (mapv :term (get-in (score {}) [:result :violations]))))
        (testing "the operator CLI uses the same scoped score"
          (let [query "Draft incident report"
                cli (with-out-str (taste/-main "score-for" query "hype and slang"))]
            (is (= (pr-str (:result (score {:query query}))) (str/trim cli)))))))))

(deftest extract-taste-signals-captures-corrections-and-rejects-noise
  (testing "positive and negative preference forms"
    (let [s1 (taste/extract-taste-signals "Prefer Babashka over Python for scripting.")
          s2 (taste/extract-taste-signals "Use rg instead of grep.")
          s3 (taste/extract-taste-signals "Never use npm in this repo.")
          s4 (taste/extract-taste-signals "Don't use innerHTML in web views.")
          s5 (taste/extract-taste-signals "Always use atomic writes.")]
      (is (= 1 (count s1)))
      (is (= :prefer (:polarity (first s1))))
      (is (= ["babashka"] (:prefer-terms (first s1))))
      (is (= ["python"] (:avoid-terms (first s1))))
      (is (= 1 (count s2)))
      (is (= ["rg"] (:prefer-terms (first s2))))
      (is (= ["grep"] (:avoid-terms (first s2))))
      (is (= 1 (count s3)))
      (is (= :avoid (:polarity (first s3))))
      (is (= ["npm"] (:avoid-terms (first s3))))
      (is (= 1 (count s4)))
      (is (= :avoid (:polarity (first s4))))
      (is (= ["innerhtml"] (:avoid-terms (first s4))))
      (is (= 1 (count s5)))
      (is (= :prefer (:polarity (first s5))))))
  (testing "negative guards reject questions, code fences, stopwords, and rambles"
    (is (empty? (taste/extract-taste-signals "Should we prefer Python over Babashka?")))
    (is (empty? (taste/extract-taste-signals "```\nNever use npm\n```")))
    (is (empty? (taste/extract-taste-signals "Don't use it.")))
    (is (empty? (taste/extract-taste-signals "Never use this.")))
    (is (empty? (taste/extract-taste-signals (str "Never use " (apply str (repeat 150 "a"))))))))

(deftest record-reinforces-confidence-and-supersedes-contradictions
  (with-tmp-home
    (fn [_]
      (let [r1 (taste/record! {:rule "Never use npm"
                               :polarity :avoid
                               :domain :code
                               :avoid-terms ["npm"]
                               :source :distilled
                               :examples {:bad ["npm install foo"]}})
            r2 (taste/record! {:rule "Never use npm"
                               :polarity :avoid
                               :domain :code
                               :avoid-terms ["npm"]
                               :source :distilled
                               :examples {:bad ["npm run build"]}})]
        (is (= (:id r1) (:id r2)))
        (is (= 2 (:reinforcements r2)))
        (is (> (:confidence r2) (:confidence r1)))
        (is (= 2 (count (get-in r2 [:examples :bad])))))
      (testing "opposite polarity supersedes prior rule on same primary term"
        (let [old-r (taste/record! {:rule "Always use yarn"
                                    :polarity :prefer
                                    :prefer-terms ["yarn"]})
              new-r (taste/record! {:rule "Never use yarn"
                                    :polarity :avoid
                                    :avoid-terms ["yarn"]})
              active (taste/list-rules {})]
          (is (some #(= (:id new-r) (:id %)) active))
          (is (not (some #(= (:id old-r) (:id %)) active)))
          (is (= (:id new-r) (:superseded-by (taste/get-rule (:id old-r))))))))))

(deftest distill-turn-only-reads-user-input-never-assistant-final
  (with-tmp-home
    (fn [_]
      (let [recorded (taste/distill-turn!
                      {:user/input "Prefer Babashka over Python."
                       :assistant/final "Got it! Never use Clojure. Always use Perl."})]
        (is (= 1 (count recorded)))
        (is (= 1 (count (taste/list-rules {}))))
        (is (some #(= ["babashka"] (:prefer-terms %)) (taste/list-rules {})))))))

(deftest score-output-checks-word-boundaries-and-computes-score
  (with-tmp-home
    (fn [_]
      (taste/record! {:rule "Prefer Babashka over npm"
                      :polarity :prefer
                      :domain :code
                      :prefer-terms ["babashka"]
                      :avoid-terms ["npm"]})
      (let [bad (taste/score-output "Run npm install to build." {:domain :code})
            boundary-ok (taste/score-output "Use unpmx and babashka here." {:domain :code})]
        (is (false? (:passed? bad)))
        (is (< (:score bad) 100))
        (is (= 1 (count (:violations bad))))
        (is (true? (:passed? boundary-ok)))
        (is (= 100 (:score boundary-ok)))
        (is (seq (:matched-prefers boundary-ok)))))))

(deftest pack-context-returns-nil-when-empty-and-respects-budget
  (with-tmp-home
    (fn [_]
      (is (nil? (taste/pack-context "build script" {})))
      (dotimes [i 12]
        (taste/record! {:rule (str "Prefer clean-pattern-" i " over legacy-pattern-" i " in all modules")
                        :polarity :prefer
                        :domain :code
                        :prefer-terms [(str "clean-pattern-" i)]
                        :avoid-terms [(str "legacy-pattern-" i)]
                        :pinned? (= i 0)}))
      (let [packed (taste/pack-context "clean-pattern-5" {:budget-chars 320})]
        (is (string? packed))
        (is (str/includes? packed "## Learned Taste Profile"))
        (is (str/includes? packed "clean-pattern-0"))
        (is (<= (count packed) 320))))))

(deftest autonomy-wiring-integrates-taste-pack-distill-and-tool
  (with-tmp-home
    (fn [tmp]
      (let [res-rec ((get (wiring/tool-handlers) "taste_profile")
                     {:action "record"
                      :rule "Never use innerHTML"
                      :polarity "avoid"
                      :domain "ui"
                      :avoid_terms ["innerHTML"]
                      :pinned true})
            ctx (wiring/enrich-turn-context {:session/id "t-1" :cwd tmp :hooks/enabled? false}
                                            "render ui panel with innerHTML"
                                            []
                                            {:skip-telemetry? true})
            shared-ctx (wiring/enrich-turn-context {:session/id "t-2" :cwd tmp :hooks/enabled? false :session/shared? true}
                                                   "render ui panel with innerHTML"
                                                   []
                                                   {:skip-telemetry? true})
            score-res ((get (wiring/tool-handlers) "taste_profile")
                       {:action "score" :text "el.innerHTML = x" :domain "ui"})]
        (is (= :ok (:status res-rec)))
        (is (str/includes? (str (:extra-system ctx)) "Learned Taste Profile"))
        (is (str/includes? (str (:extra-system ctx)) "Never use innerHTML"))
        (is (not (str/includes? (str (:extra-system shared-ctx)) "Learned Taste Profile")))
        (is (= :ok (:status score-res)))
        (is (false? (get-in score-res [:result :passed?]))))
      (wiring/on-turn-finished! {:session/id "t-3" :cwd tmp :hooks/enabled? false :autonomy/record-in-tests? true}
                                "Prefer rg over grep."
                                {:turn/ok true :assistant/final "Done." :tool/results []})
      (is (some #(= ["rg"] (:prefer-terms %)) (taste/list-rules {}))))))

(deftest taste-recall-preview-agrees-with-private-turn
  (with-tmp-home
    (fn [tmp]
      (let [tool (get (wiring/tool-handlers) "taste_profile")
            prose (taste/record! {:rule "Use sentence case in release notes" :prefer-terms ["release notes"] :domain :prose})
            code (taste/record! {:rule "Never use npm in builds" :avoid-terms ["npm"] :domain :code})
            pinned (taste/record! {:rule "Prefer ordinary wording" :pinned? true})
            pin {:rule-id (:id pinned) :reason :pinned}
            ctx {:cwd tmp :hooks/enabled? false :outbox-root (str (fs/path tmp "outbox"))}]
        (doseq [[query match] [["Draft release notes" {:rule-id (:id prose) :reason :term :matches ["release notes"]}]
                               ["Run npm install" {:rule-id (:id code) :reason :term :matches ["npm"]}]
                               ["Check unpmx" nil] ["List open goals" nil] ["" nil]]]
          (testing (pr-str query)
            (let [expected (cond-> [pin] match (conj match))
                  preview (tool {:action "pack" :query query})
                  enriched (wiring/enrich-turn-context ctx query [] {:skip-telemetry? true})]
              (is (= expected (:selected preview)))
              (is (= (count expected) (:eligible-count preview)))
              (is (= (taste/pack-context query) (:context preview)))
              (is (str/includes? (str (:extra-system enriched)) (:context preview))))))
        (is (= [pin] (:selected (tool {:action "pack" :query "unrelated" :domain "code"}))))
        (taste/forget! (:id pinned) {:force? true})
        (is (nil? (taste/pack-context "unrelated" {:domain :code})))))))

(deftest taste-recall-uses-phrases-and-skips-oversized-rules
  (with-tmp-home
    (fn [_]
      (let [tool (get (wiring/tool-handlers) "taste_profile")
            long-rule (taste/record! {:rule (apply str (repeat 150 "x")) :pinned? true})
            short-rule (taste/record! {:rule "Prefer atomic writes"})
            query "Check atomic writes"
            packed (taste/pack-context query {:budget-chars 70})]
        (is (= (str "## Learned Taste Profile\n- [code/prefer] " (:rule short-rule)) packed))
        (is (= [{:rule-id (:id long-rule) :reason :pinned}
                {:rule-id (:id short-rule) :reason :phrase :matches ["atomic writes"]}]
               (:selected (tool {:action "pack" :query query}))))
        (is (= [{:rule-id (:id long-rule) :reason :pinned}]
               (:selected (tool {:action "pack" :query "Please check atomic"}))))))))

(deftest private-taste-recall-applies-contrastive-examples
  (with-tmp-home
    (fn [tmp]
      (let [tool (get (wiring/tool-handlers) "taste_profile")
            cfg {:cwd tmp :hooks/enabled? false :outbox-root (str (fs/path tmp "outbox"))}
            turn (fn [q shared?]
                   (str (:extra-system (wiring/enrich-turn-context
                                        (assoc cfg :session/shared? shared?) q [] {:skip-telemetry? true}))))
            query "Draft release notes"
            base "## Learned Taste Profile\n- [prose/prefer] Use sentence case in release notes"
            expected (str base "\n  - Preferred example: \"Fix backup retries\""
                          "\n  - Avoid example: \"Backup Retry Fix!!!\"")]
        (doseq [[term good bad] [["release notes" "Fix backup retries" "Backup Retry Fix!!!"]
                                 ["invoice" "Send invoice now" "INVOICE PLEASE"]]]
          (is (= :ok (:status (tool {:action "record" :rule (str "Use sentence case in " term)
                                     :prefer_terms [term] :domain "prose"
                                     :good_example good :bad_example bad})))))
        (let [preview (tool {:action "pack" :query query})]
          (is (= expected (:context preview)))
          (is (= 1 (count (:selected preview))))
          (is (str/includes? (turn query false) expected))
          (is (not (re-find #"Send invoice now|INVOICE PLEASE" (turn query false)))))
        (doseq [context [(turn "Check build status" false) (turn query true)]]
          (is (not (str/includes? context "Learned Taste Profile")))
          (is (not (re-find #"Fix backup retries|Backup Retry Fix!!!|Send invoice now|INVOICE PLEASE" context))))
        (is (= expected (taste/pack-context query {:budget-chars (count expected)})))
        (is (= base (taste/pack-context query {:budget-chars (dec (count expected))})))
        (let [other (taste/record! {:rule "Keep release notes short" :domain :prose
                                   :prefer-terms ["release notes"]})
              rule-only-cost (+ (count base) (count "\n- [prose/prefer] ") (count (:rule other)))
              packed (taste/pack-context query {:budget-chars rule-only-cost})]
          (is (= rule-only-cost (count packed)))
          (is (str/includes? packed (:rule other)))
          (is (not (str/includes? packed "Preferred example"))))))))

(deftest explicit-taste-cues-control-private-recall-without-changing-scoring
  (with-tmp-home
    (fn [tmp]
      (let [tool (get (wiring/tool-handlers) "taste_profile")
            cfg {:cwd tmp :hooks/enabled? false :outbox-root (str (fs/path tmp "outbox"))}
            turn (fn [query shared?]
                   (str (:extra-system (wiring/enrich-turn-context
                                        (assoc cfg :session/shared? shared?) query [] {:skip-telemetry? true}))))
            args {:action "record" :rule "Use sentence case headings" :domain "prose"
                  :prefer_terms ["sentence case"] :avoid_terms ["title case"]
                  :good_example "Fix backup retries" :bad_example "Fix Backup Retries"}
            rec (:rule (tool (assoc args :recall_terms [" Release notes " "changelog entry" ""])))
            id (:id rec)
            pack #(tool {:action "pack" :query %})
            revise #(tool {:action "revise" :id id :recall_terms %})
            scores #(mapv (fn [text] (get-in (tool {:action "score" :text text :domain "prose"}) [:result :score]))
                          ["sentence case" "title case" "release notes"])]
        (is (= ["release notes" "changelog entry"] (:recall-terms (taste/get-rule id))))
        (doseq [[query match] [["Draft release notes" "release notes"] ["Write a changelog entry" "changelog entry"]]]
          (let [{:keys [context selected]} (pack query)]
            (is (= [{:rule-id id :reason :cue :matches [match]}] selected))
            (is (= 152 (count context)))
            (is (str/includes? (turn query false) "Fix backup retries"))))
        (doseq [query ["Explain sentence case" "Compare title case fonts" "Draft prerelease notes" "Check the weather"]]
          (is (empty? (:context (pack query))))
          (is (not (str/includes? (turn query false) "Learned Taste Profile"))))
        (is (not (str/includes? (turn "Draft release notes" true) "Learned Taste Profile")))
        (is (= [100 79 100] (scores)))
        (is (= ["release notes" "changelog entry"] (:recall-terms (:rule (tool args)))))
        (let [before (scores)
              result (revise ["incident recap"])]
          (is (= [:ok id ["incident recap"]]
                 [(:status result) (:id (:rule result)) (:recall-terms (taste/get-rule id))]))
          (is (= before (scores))))
        (is (empty? (:context (pack "Draft release notes"))))
        (is (= [{:rule-id id :reason :cue :matches ["incident recap"]}]
               (:selected (pack "Write an incident recap"))))
        (is (= :ok (:status (revise []))))
        (is (= [{:rule-id id :reason :term :matches ["sentence case"]}]
               (:selected (pack "Explain sentence case"))))))))

(deftest active-taste-revision-updates-scoring-and-private-recall
  (with-tmp-home
    (fn [tmp]
      (let [tool (get (wiring/tool-handlers) "taste_profile")
            cfg {:cwd tmp :hooks/enabled? false :outbox-root (str (fs/path tmp "outbox"))}
            query "format as table"
            turn (fn [q shared?]
                   (str (:extra-system (wiring/enrich-turn-context
                                        (assoc cfg :session/shared? shared?) q [] {:skip-telemetry? true}))))
            old (:rule (tool {:action "record" :rule "Reply with bullets" :domain "prose"
                              :prefer_terms ["bullets"] :avoid_terms ["grid"]
                              :good_example "- Shipped" :bad_example "[grid]"}))
            revise #(tool (merge {:action "revise" :id (:id old)} %))
            response (revise {:rule "Reply with a table" :prefer_terms ["table"] :avoid_terms ["bullets"]
                              :good_example "| Shipped |" :bad_example "- Shipped"})
            score #(get-in (tool {:action "score" :text % :domain "prose"}) [:result :score])
            packs (mapv #(:context (tool {:action "pack" :query % :domain "prose"}))
                        [query "format as bullets" "weather forecast"])
            current (taste/get-rule (:id old))]
        (is (= :ok (:status response)))
        (is (= [(:id old)] (mapv :id (taste/list-rules))))
        (is (= (select-keys old [:domain :polarity :confidence :reinforcements :pinned?])
               (select-keys current [:domain :polarity :confidence :reinforcements :pinned?])))
        (is (= [100 79 100] (mapv score ["table" "bullets" "grid"])))
        (is (= [128 128 0] (mapv count packs)))
        (is (= {:good ["| Shipped |"] :bad ["- Shipped"]} (:examples current)))
        (is (str/includes? (turn query false) (str "Preferred example: " (pr-str "| Shipped |"))))
        (is (not (str/includes? (turn query true) "Learned Taste Profile")))
        (is (= (:id old) (get-in (tool {:action "record" :rule "Reply with a table"}) [:rule :id])))
        (let [recreated (:rule (tool {:action "record" :rule "Reply with bullets"}))]
          (is (not= (:id old) (:id recreated)))
          (doseq [patch [{} {:rule " "} {:rule "Reply with bullets"} {:id "missing" :rule "New rule"}]]
            (let [before (taste/load-store)]
              (is (= :error (:status (revise patch))))
              (is (= before (taste/load-store))))))
        (let [cleared (:rule (revise {:good_example "" :avoid_terms []}))]
          (is (= {:good [] :bad ["- Shipped"]} (:examples cleared)))
          (is (= ["table"] (:prefer-terms cleared)))
          (is (= [] (:avoid-terms cleared))))))))

(deftest conditional-taste-recall-scopes-private-turns-without-changing-scores
  (with-tmp-home
    (fn [tmp]
      (let [tool (get (wiring/tool-handlers) "taste_profile")
            cfg {:cwd tmp :hooks/enabled? false :outbox-root (str (fs/path tmp "outbox"))}
            args {:action "record" :rule "Use sentence case headings" :domain "prose"
                  :prefer_terms ["sentence case"] :avoid_terms ["title case"]
                  :good_example "Fix backup retries" :bad_example "Fix Backup Retries"
                  :recall_terms ["release notes" "changelog entry"]
                  :require_terms [" Customer-facing " "Draft" "draft"]
                  :exclude_terms ["internal review" "incident drill"]}
            id (get-in (tool args) [:rule :id])
            revise #(tool (merge {:action "revise" :id id} %))
            pack #(tool {:action "pack" :query %})
            injected? (fn [query shared?]
                        (str/includes?
                         (str (:extra-system (wiring/enrich-turn-context
                                              (assoc cfg :session/shared? shared?) query []
                                              {:skip-telemetry? true})))
                         "Learned Taste Profile"))
            queries ["Draft customer-facing release notes"
                     "Draft a customer-facing changelog entry"
                     "Draft release notes for operators"
                     "Review customer-facing release notes"
                     "Draft customer-facing release notes for internal review"
                     "Draft a customer-facing changelog entry for an incident drill"
                     "Draft a customer-facing FAQ"
                     "Draft customer-facing prerelease notes"]
            costs #(mapv (fn [q] (count (:context (pack q)))) queries)
            scores #(mapv (fn [text] (get-in (tool {:action "score" :domain "prose" :text text})
                                             [:result :score]))
                          ["sentence case" "title case" "release notes"])]
        (is (= {:require-terms ["customer-facing" "draft"]
                :exclude-terms ["internal review" "incident drill"]}
               (select-keys (get-in (taste/load-store) [:rules id]) [:require-terms :exclude-terms])))
        (is (str/includes? (:output (tool {:action "list"})) "recall excludes"))
        (is (= [152 152 0 0 0 0 0 0] (costs)))
        (is (= [true true false false false false false false] (mapv #(injected? % false) queries)))
        (is (not (injected? (first queries) true)))
        (is (= [{:rule-id id :reason :cue :matches ["release notes"]
                 :required-matches ["customer-facing" "draft"]}]
               (:selected (pack (first queries)))))
        (is (= [100 79 100] (scores)))
        (let [stored (taste/load-store)]
          (is (= :error (:status (revise {:require_terms [""]}))))
          (is (= :error (:status (tool (assoc args :exclude_terms (vec (repeat 9 "review")))))))
          (is (= stored (taste/load-store))))
        (is (= id (get-in (tool (dissoc args :require_terms :exclude_terms)) [:rule :id])))
        (is (empty? (:selected (pack (nth queries 4)))))
        (let [before (scores)]
          (is (= :ok (:status (revise {:exclude_terms []}))))
          (is (= [152 152 0 0 152 152 0 0] (costs)))
          (is (= before (scores))))
        (is (= :ok (:status (revise {:require_terms []}))))
        (is (= [152 152 152 152 152 152 0 0] (costs)))
        (is (true? (get-in (tool (assoc args :pinned true)) [:rule :pinned?])))
        (is (= :ok (:status (revise {:require_terms ["release"] :exclude_terms ["internal review"]}))))
        (is (= [{:rule-id id :reason :pinned :required-matches ["release"]}]
               (:selected (pack "Review the RELEASE"))))
        (doseq [query ["Review the prerelease" "Release for INTERNAL REVIEW"]]
          (is (empty? (:selected (pack query)))))))))

(deftest compare-taste-revision-before-saving
  (with-tmp-home
    (fn [_]
      (let [tool (get (wiring/tool-handlers) "taste_profile")
            target (taste/record! {:rule (str "Summarize widget changes " (apply str (repeat 170 "w")))
                                  :recall-terms ["widget"] :confidence 0.99})
            _ (doseq [n (range 4)]
                (taste/record! {:rule (str "Summarize build detail " n " " (apply str (repeat 170 "b")))
                                :recall-terms ["build"] :confidence 0.8}))
            queries ["build widget" "build widget quotation" "build dashboard"]
            args {:action "compare" :id (:id target) :queries queries
                  :exclude_terms ["quotation"] :require_terms ["widget"]}
            store (taste/load-store)
            report (tool args)
            rows (:rows report)
            pack-summary (fn [query]
                           (let [{:keys [context selected eligible-count]} (tool {:action "pack" :query query})]
                             {:context-chars (count context) :eligible-count eligible-count
                              :packed-count (count selected)
                              :target-packed? (boolean (some #(= (:id target) (:rule-id %)) selected))}))]
        (is (= :ok (:status report)))
        (is (= [1 2 3] (mapv :query-index rows)))
        (is (= (mapv pack-summary queries) (mapv :before rows)))
        (is (= [true true false] (mapv #(get-in % [:before :target-packed?]) rows)))
        (is (= [true false false] (mapv #(get-in % [:draft :target-packed?]) rows)))
        (is (= [884 884 884] (mapv #(get-in % [:draft :context-chars]) rows)))
        (is (= [[0 0] [1 1] [0 0]] (mapv (juxt :entered-count :exited-count) rows)))
        (is (not-any? #(str/includes? (str (:output report)) %) (conj queries (:rule target))))
        (doseq [bad [nil [] [" "] [1] (vec (repeat 9 "widget")) [(apply str (repeat 2001 "x"))]]]
          (is (str/includes? (str (:error/message (tool (assoc args :queries bad)))) "1–8")))
        (is (= :error (:status (tool (assoc args :id "missing")))))
        (is (= store (taste/load-store)))
        (is (= :ok (:status (tool (assoc (dissoc args :queries) :action "revise")))))
        (is (= (mapv pack-summary queries) (mapv :draft rows)))))))

(deftest explain-recall-traces-the-wired-packer
  (with-tmp-home
    (fn [_]
      (let [rules (concat [{:rule "Use sealed widgets" :recall-terms ["widget"] :require-terms ["build"]}
                           {:rule "Use legacy widgets" :recall-terms ["widget"] :exclude-terms ["build"]}
                           {:rule "Prefer working widgets" :recall-terms ["widget"]}
                           {:rule "Use sorted imports" :recall-terms ["imports"]}
                           {:rule "Use hardened widgets" :recall-terms ["widget"] :require-terms ["audit"]}
                           {:rule (str "Oversize " (apply str (repeat 895 "x"))) :pinned? true}]
                          (for [letter ["a" "b" "c" "d"]]
                            {:rule (str "Pinned " (apply str (repeat 240 letter))) :pinned? true}))
            ids (mapv #(:id (taste/record! (assoc % :source :explicit))) rules)
            tool (get (wiring/tool-handlers) "taste_profile")
            query "build widget"
            pack (tool {:action "pack" :query query})
            args {:action "explain" :query query}
            report (tool args)
            rows (into {} (map (juxt :rule-id identity)) (:decisions report))]
        (is (= :ok (:status report)))
        (is (= {:packed 5 :over-budget 2 :excluded 1 :missing-required 1 :no-match 1}
               (:decision-counts report)))
        (is (= 10 (:considered-count report) (count rows)))
        (is (= 764 (:context-chars report) (count (:context pack))))
        (is (= (mapv :rule-id (:selected pack))
               (mapv :rule-id (filter #(= :packed (:decision %)) (:decisions report)))))
        (is (= [:packed :excluded :packed :no-match :missing-required]
               (mapv #(get-in rows [% :decision]) (take 5 ids))))
        (is (= ["build" "audit"] (mapv #(get-in rows [% :term]) [(nth ids 1) (nth ids 4)])))
        (is (not (str/includes? (str (:output report)) "Use sealed widgets")))
        (is (= (edn/read-string (:output report))
               (edn/read-string (with-out-str (taste/-main "explain" query)))))
        (is (= :error (:status (tool (assoc args :query " ")))))
        (testing "a focused lookup can reach past the displayed decisions"
          (let [more (mapv #(taste/record! {:rule (str "Only for migration " %) :source :explicit
                                          :recall-terms ["migration"]})
                           (range 23))
                summary (tool args)
                unseen (first (remove (into #{} (map :rule-id) (:decisions summary)) (map :id more)))
                focused (tool (assoc args :id unseen))]
            (is (some? unseen))
            (is (= [33 20 13] ((juxt :considered-count (comp count :decisions) :omitted-count) summary)))
            (is (= [{:rule-id unseen :decision :no-match}] (:decisions focused)))
            (is (= (:decision-counts summary) (:decision-counts focused)))))))))

(deftest taste-profile-audit-detects-contradictions-redundancy-and-unreachable-rules
  ;; ADR 0192: deterministic hygiene audit respects disjoint scopes and flags real conflicts
  (with-tmp-home
    (fn [_tmp]
      (let [tool (get (wiring/tool-handlers) "taste_profile")]
        (let [clean (tool {:action "audit"})]
          (is (= :ok (:status clean)))
          (is (true? (:ok? clean)))
          (is (= 0 (:issue-count clean))))
        ;; Disjoint scoped pair must not trigger a false-positive contradiction
        (tool {:action "record" :rule "Use json for API" :domain "code"
               :prefer_terms ["json"] :require_terms ["api"] :exclude_terms ["cli"]})
        (tool {:action "record" :rule "Avoid json for CLI" :domain "code"
               :avoid_terms ["json"] :require_terms ["cli"] :exclude_terms ["api"]})
        (let [disjoint (tool {:action "audit" :domain "code"})]
          (is (true? (:ok? disjoint)))
          (is (= 0 (:issue-count disjoint)))
          (is (empty? (:contradictions disjoint))))
        ;; Contradiction, same-domain redundancy, and unreachable rules
        ;; (Seeded directly as legacy/hand-edited rules since ADR 0234 `record!` now supersedes crossed-term conflicts.)
        (tool {:action "record" :rule "Prefer babashka scripts" :domain "ops" :prefer_terms ["babashka"]})
        (tool {:action "record" :rule "Use babashka everywhere" :domain "ops" :prefer_terms ["babashka"]})
        (let [sp (str (fs/path (config/home) "state" "taste.edn"))
              st (edn/read-string (slurp sp))]
          (spit sp (pr-str (assoc-in st [:rules "tst-legacy-avoid"]
                                     {:id "tst-legacy-avoid" :key "prefer::avoid babashka scripts"
                                      :polarity :avoid :domain :ops :rule "Avoid babashka scripts"
                                      :prefer-terms [] :avoid-terms ["babashka"]
                                      :confidence 0.8 :reinforcements 1 :source :explicit
                                      :pinned? false :superseded-by nil}))))
        (tool {:action "record" :rule "Impossible scope rule" :domain "ops"
               :prefer_terms ["edn"] :require_terms ["deploy"] :exclude_terms ["deploy"]})
        (tool {:action "record" :rule "always prefer it" :domain "ops"})
        (let [audit (tool {:action "audit" :domain "ops"})
              cli-audit (edn/read-string (with-out-str (taste/-main "audit")))]
          (is (= :ok (:status audit)))
          (is (false? (:ok? audit)))
          (is (= 5 (:checked-rules audit)))
          (is (= 2 (count (:contradictions audit))))
          (is (every? #(= ["babashka"] (:terms %)) (:contradictions audit)))
          (is (= 1 (count (:redundant audit))))
          (is (= #{:require-exclude-conflict :no-recall-trigger}
                 (set (map :reason (:unreachable audit)))))
          (is (= 7 (:checked-rules cli-audit)))
          (is (false? (:ok? cli-audit))))))))

(deftest taste-profile-rank-orders-candidates-by-bad-exemplars-and-prefer-terms
  ;; ADR 0196: deterministic Best-of-N candidate ranking + verbatim bad-exemplar drift check
  (with-tmp-home
    (fn [_tmp]
      (let [tool (get (wiring/tool-handlers) "taste_profile")]
        (tool {:action "record" :rule "Reply with a table" :domain "prose"
               :prefer_terms ["table"] :avoid_terms ["bullets"]
               :good_example "| Shipped |" :bad_example "- Shipped"})
        (let [res (tool {:action "rank" :domain "prose" :query "format as table"
                         :candidates ["Status update:\n- Shipped v1"
                                      "Status update: v1 is live."
                                      "Status table: | Shipped | v1 |"]})
              unmatched (tool {:action "rank" :domain "prose" :query "weather forecast"
                               :candidates ["Sunny day" "Rainy day"]})
              bad-input (tool {:action "rank" :candidates ["only one"]})]
          (is (= :ok (:status res)))
          (is (= 3 (:winner-index res)))
          (is (false? (:tie? res)))
          (is (= 1 (:checked-rules res)))
          (is (= [3 2 1] (mapv :candidate-index (:ranking res))))
          (is (= [100 100 85] (mapv :effective-score (:ranking res))))
          (is (= [0 0 1] (mapv :bad-exemplar-count (:ranking res))))
          (is (= [1 0 0] (mapv :matched-prefers-count (:ranking res))))
          (is (= :ok (:status unmatched)))
          (is (nil? (:winner-index unmatched)))
          (is (= 0 (:checked-rules unmatched)))
          (is (= :error (:status bad-input))))))))

(deftest one-off-scope-never-becomes-a-standing-rule
  ;; A request scoped to one occurrence is not a preference; persisting it as one
  ;; makes the operator pay for a throwaway instruction forever.
  (testing "clauses scoped to one occurrence carry no taste signal"
    (doseq [s ["For this reply only, don't use bullet points."
               "Don't use em dashes in this file only."
               "Just this once, always use tabs instead of spaces."
               "Avoid the word synergy for now."
               "Don't save anything."
               "Never remember this."]]
      (is (empty? (taste/extract-taste-signals s)) s)))
  (testing "a durable framing still anchors the rule it introduces"
    (let [s (taste/extract-taste-signals "From now on never use semicolons.")]
      (is (= 1 (count s)))
      (is (= :avoid (:polarity (first s))))
      (is (= ["semicolons"] (:avoid-terms (first s))))))
  (testing "unframed rules are unchanged"
    (doseq [s ["Never use semicolons."
               "Never store credentials in git."
               "Never record this in the changelog."]]
      (is (= 1 (count (taste/extract-taste-signals s))) s))))
