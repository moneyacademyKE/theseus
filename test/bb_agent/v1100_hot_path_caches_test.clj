(ns bb-agent.v1100-hot-path-caches-test
  "Red/green TDD for v1.100.0 (ADR 0116): sound (mtime, size) caches for
   skill/discover-skills, brain/load-brain-context, and session/list-metadata."
  (:require [babashka.fs :as fs]
            [bb-agent.brain :as brain]
            [bb-agent.config :as config]
            [bb-agent.session :as session]
            [bb-agent.skill :as skill]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest skill-discovery-caches-by-mtime-and-invalidates-on-edit-add-delete
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v1100-skill-"}))
        sdir (fs/path tmp "skills")
        s1 (fs/path sdir "alpha")
        s2 (fs/path sdir "beta")]
    (try
      (fs/create-dirs s1)
      (spit (str (fs/path s1 "SKILL.md")) "---\nname: alpha\ndescription: first v1\n---\nbody1\n")
      (let [calls (atom 0)
            orig-parse skill/parse-skill]
        (with-redefs [config/home (constantly tmp)
                      skill/parse-skill (fn [raw] (swap! calls inc) (orig-parse raw))]
          (testing "first discovery parses SKILL.md, second warm call hits cache with zero parses"
            (let [r1 (skill/discover-all-skills)
                  c1 @calls
                  r2 (skill/discover-all-skills)
                  c2 @calls]
              (is (= 1 (count r1)))
              (is (= "first v1" (:description (first r1))))
              (is (= 1 c1))
              (is (= r1 r2))
              (is (= 1 c2) "warm call must not re-parse unchanged SKILL.md")))
          (testing "editing SKILL.md invalidates cache immediately"
            (spit (str (fs/path s1 "SKILL.md")) "---\nname: alpha\ndescription: updated description v2\n---\nbody2\n")
            (let [r3 (skill/discover-all-skills)]
              (is (= "updated description v2" (:description (first r3))))
              (is (= 2 @calls))))
          (testing "adding and deleting a skill directory updates result immediately"
            (fs/create-dirs s2)
            (spit (str (fs/path s2 "SKILL.md")) "---\nname: beta\ndescription: second\n---\nb2\n")
            (is (= ["alpha" "beta"] (mapv :name (skill/discover-all-skills))))
            (fs/delete-tree s2)
            (is (= ["alpha"] (mapv :name (skill/discover-all-skills)))))))
      (finally (fs/delete-tree tmp)))))

(deftest brain-context-caches-by-dir-fingerprint-and-invalidates-soundly
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v1100-brain-"}))
        bdir (str (fs/path tmp "brain"))
        kdir (fs/path bdir "knowledge")]
    (try
      (fs/create-dirs kdir)
      (spit (str (fs/path bdir "SOUL.md")) "Soul v1")
      (spit (str (fs/path bdir "improvements.md")) "line1\nline2\n")
      (spit (str (fs/path kdir "ops.md")) "Owns: ops v1\nbody")
      (let [calls (atom 0)
            orig-load brain/load-brain]
        (with-redefs [brain/load-brain (fn [d] (swap! calls inc) (orig-load d))]
          (testing "warm load-brain-context hits cache without calling load-brain"
            (let [ctx1 (brain/load-brain-context bdir)
                  c1 @calls
                  ctx2 (brain/load-brain-context bdir)
                  c2 @calls]
              (is (str/includes? ctx1 "Soul v1"))
              (is (str/includes? ctx1 "ops v1"))
              (is (= 1 c1))
              (is (= ctx1 ctx2))
              (is (= 1 c2) "warm call must hit brain-context cache")))
          (testing "editing identity, ledger, or knowledge invalidates immediately"
            (spit (str (fs/path bdir "SOUL.md")) "Soul v2 longer")
            (is (str/includes? (brain/load-brain-context bdir) "Soul v2 longer"))
            (is (= 2 @calls))
            (spit (str (fs/path kdir "ops.md")) "Owns: ops v2 updated\nbody")
            (is (str/includes? (brain/load-brain-context bdir) "ops v2 updated"))
            (is (= 3 @calls))
            (fs/delete (fs/path kdir "ops.md"))
            (is (not (str/includes? (brain/load-brain-context bdir) "ops v2 updated")))
            (is (= 4 @calls)))))
      (finally (fs/delete-tree tmp)))))

(deftest session-list-metadata-caches-by-mtime-writes-through-and-never-caches-corrupt
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v1100-sess-"}))]
    (try
      (with-redefs [config/home (constantly tmp)]
        (session/save-metadata! "s1" {:session/id "s1" :updated/at "2026-12-08T01:00:00Z" :model "m1"})
        (session/save-metadata! "s2" {:session/id "s2" :updated/at "2026-12-08T02:00:00Z" :model "m2"})
        (let [reads (atom 0)
              orig-read edn/read-string]
          (with-redefs [edn/read-string (fn [s] (swap! reads inc) (orig-read s))]
            (testing "first list-metadata populates or hits write-through cache; repeat list-metadata does zero EDN parses"
              (let [m1 (session/list-metadata)
                    r1 @reads
                    m2 (session/list-metadata)
                    r2 @reads]
                (is (= ["s2" "s1"] (mapv :session/id m1)))
                (is (= m1 m2))
                (is (= r1 r2) "repeat list-metadata must do zero EDN parses")))
            (testing "save-metadata! updates cache immediately (even same-ms)"
              (session/save-metadata! "s1" {:session/id "s1" :updated/at "2026-12-08T03:00:00Z" :model "m1-new"})
              (let [m3 (session/list-metadata)]
                (is (= ["s1" "s2"] (mapv :session/id m3)))
                (is (= "m1-new" (:model (first m3))))))
            (testing "external edit and delete invalidate immediately; corrupt EDN is skipped"
              (let [p2 (session/metadata-file "s2")
                    bad-p (session/metadata-file "broken")]
                (spit (str p2) (pr-str {:session/id "s2" :updated/at "2026-12-08T04:00:00Z" :model "m2-ext-edited"}))
                (spit (str bad-p) "{:broken ")
                (let [m4 (session/list-metadata)]
                  (is (= ["s2" "s1"] (mapv :session/id m4)))
                  (is (= "m2-ext-edited" (:model (first m4)))))
                (fs/delete p2)
                (fs/delete bad-p)
                (is (= ["s1"] (mapv :session/id (session/list-metadata)))))))))
      (finally (fs/delete-tree tmp)))))
