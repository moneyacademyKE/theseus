(ns bb-agent.blood-skill-parse-test
  (:require [babashka.fs :as fs]
            [bb-agent.blood-skill-parse :as bsp]
            [bb-agent.skill :as skill]
            [bb-agent.test-support :as sup]
            [clojure.test :refer [deftest is testing]]))

(deftest resolve-lib-precedence-and-fallback-test
  (testing ":lib opt > env > default"
    (is (= "BLOOD_SKILL_PARSE_LIB" bsp/lib-env-var))
    (is (= "/opt/libblood_skill_parse.dylib"
           (bsp/resolve-lib {:lib "/opt/libblood_skill_parse.dylib"}
                            {bsp/lib-env-var "/env/libblood_skill_parse.dylib"})))
    (is (= "/env/libblood_skill_parse.dylib"
           (bsp/resolve-lib {} {bsp/lib-env-var "/env/libblood_skill_parse.dylib"})))
    (is (= bsp/default-lib (bsp/resolve-lib {} {})))
    (is (= bsp/default-lib (bsp/resolve-lib {:lib "  "} {bsp/lib-env-var ""}))))
  (testing "missing lib or :no-ffi? returns nil and falls back cleanly"
    (is (false? (bsp/ffi-available? {:no-ffi? true})))
    (is (false? (bsp/ffi-available? {:lib "/nonexistent/libblood_skill_parse.dylib"})))
    (is (nil? (bsp/path-matches-glob? "a.clj" "*.clj" {:no-ffi? true})))
    (is (nil? (bsp/parse-skill "---\nname: a\ndescription: b\n---\nbody" {:no-ffi? true})))
    (with-redefs [bsp/ffi-available? (constantly false)]
      (is (true? (skill/path-matches-glob? "./src/a.clj" "src/**/*.clj")))
      (is (= {:name "a" :description "b" :body "body"}
             (skill/parse-skill "---\nname: a\ndescription: b\n---\nbody"))))))

(def ^:private glob-cases
  [;; Empty & nil
   ["" ""]
   [nil ""]
   ["" "*"]
   ["" "**"]
   ["" "**/"]
   ["" "?"]
   ["a" ""]
   ;; Single * (does not cross /)
   ["foo.clj" "*.clj"]
   ["a/foo.clj" "*.clj"]
   ["src/app/core.clj" "src/*/core.clj"]
   ["src/a/b/core.clj" "src/*/core.clj"]
   ["src/core.clj" "src/*/core.clj"]
   ;; **/ (zero or more segments)
   ["foo.clj" "**/*.clj"]
   ["a/foo.clj" "**/*.clj"]
   ["a/b/c/foo.clj" "**/*.clj"]
   ["a/b" "a/**/b"]
   ["a/x/b" "a/**/b"]
   ["a/x/y/b" "a/**/b"]
   ["ab" "a/**/b"]
   ;; ** (any chars including /)
   ["a/b/c" "a/b/**"]
   ["a/b/" "a/b/**"]
   ["a/b" "a/b/**"]
   ["a/b/c/d.txt" "a/**.txt"]
   ["a.txt" "a/**.txt"]
   ;; ? (single char except /)
   ["a/x" "a/?"]
   ["a/xy" "a/?"]
   ["a/" "a/?"]
   ["a/b/c" "a/?/c"]
   ["a//c" "a/?/c"]
   ;; Backslash & leading ./ normalization
   ["./src/a.clj" "src/*.clj"]
   [".\\src\\a.clj" "src\\*.clj"]
   ["././src/a.clj" "./src/*.clj"]
   ["././src/a.clj" "src/*.clj"]
   ["./" ""]
   ["src\\nested\\file.edn" "src/**/*.edn"]
   ;; Regex metachars matched literally
   ["a.b+c^d$e(f)g{h}|i[j]k" "a.b+c^d$e(f)g{h}|i[j]k"]
   ["axb+c^d$e(f)g{h}|i[j]k" "a.b+c^d$e(f)g{h}|i[j]k"]
   ["src/[id]/page.tsx" "src/[id]/*.tsx"]
   ["src/i/page.tsx" "src/[id]/*.tsx"]
   ["a(1).txt" "a(1).*"]
   ;; Multi-star runs & backtracking
   ["foo" "***/foo"]
   ["a/b/foo" "***/foo"]
   ["foo" "****/foo"]
   ["a/b/foo" "****/foo"]
   ["aaaaaaaaaaaaaaaaaaaaab" "*a*a*a*a*a*a*b"]
   ["aaaaaaaaaaaaaaaaaaaaac" "*a*a*a*a*a*a*b"]
   ;; UTF-8 codepoints with ? and literals
   ["café.md" "caf?.md"]
   ["a/日本語/z.clj" "a/???/z.clj"]
   ["a/日本語/z.clj" "a/??/z.clj"]])

(defn- capture-parse [f raw]
  (try
    [:ok (f raw)]
    (catch clojure.lang.ExceptionInfo e
      [:err (ex-message e) (ex-data e)])))

(def ^:private synthetic-skills
  [;; Valid minimal
   "---\nname: minimal\ndescription: A minimal skill\n---\nHello world."
   ;; CRLF fences + empty body + no trailing newline
   "---\r\nname: crlf-skill\r\ndescription: Windows line endings\r\n---"
   ;; Full frontmatter with globs expansion, distinct, requires, trust, YAML continuations
   (str "---\n"
        "name: full_skill-1\n"
        "description: Full featured skill: with colons & \"quotes\"\n"
        "globs: *.clj, src/**/*.edn, *.clj, , docs/*.md\n"
        "requires-bins: git, bb, git, rg+\n"
        "requires-env: HOME, _MY_TOKEN_2, HOME\n"
        "trust:  Verified \n"
        "nested:\n"
        "  - ignored item\n"
        "  indented: ignored\n"
        "---\n"
        "# Heading\n"
        "Body with --- inside body, tabs\t, quotes \"hi\", backslash \\, and 日本語 🎉\n")
   ;; Duplicate keys (last wins)
   "---\nname: first\nname: second\ndescription: d1\ndescription: d2\n---\nbody\n"
   ;; Invalid: missing fences
   "no fences at all"
   "---\nname: unclosed\ndescription: missing close"
   "---\nname: trailing-space\ndescription: close has space\n--- \nbody"
   ;; Invalid: missing name/description
   "---\n---\nbody"
   "---\nname: only-name\n---\nbody"
   "---\ndescription: only-desc\n---\nbody"
   "---\nname:   \ndescription: blank name\n---\nbody"
   ;; Invalid: bad slug
   "---\nname: BadSlug\ndescription: uppercase\n---\nbody"
   "---\nname: -leading-dash\ndescription: dash\n---\nbody"
   "---\nname: ../evil\ndescription: traversal\n---\nbody"
   ;; Invalid: requires-bins / requires-env (including empty & trailing comma & precedence)
   "---\nname: ok\ndescription: hi\nrequires-bins: ./bad\n---\nbody"
   "---\nname: ok\ndescription: hi\nrequires-bins: git,\n---\nbody"
   "---\nname: ok\ndescription: hi\nrequires-bins:\n---\nbody"
   "---\nname: ok\ndescription: hi\nrequires-env: 1BAD\n---\nbody"
   "---\nname: ok\ndescription: hi\nrequires-env: FOO=bar\n---\nbody"
   "---\nname: ok\ndescription: hi\nrequires-env:\n---\nbody"
   ;; Invalid multiple errors: requires-bins checked BEFORE missing name/desc
   "---\nrequires-bins: ./bad\n---\nbody"])

(defn- real-skill-files []
  (let [roots ["/Users/moe/.agents/skills"
               "/Users/moe/theseus/theseus/skills"]]
    (->> roots
         (filter fs/directory?)
         (mapcat #(fs/glob % "*/SKILL.md"))
         (map str)
         sort
         vec)))

(deftest live-native-parity-overflow-and-benchmark-test
  (sup/live (bsp/ffi-available?)
    (testing "100% parity across 45+ glob edge cases"
      (is (>= (count glob-cases) 35))
      (doseq [[p g] glob-cases]
        (let [expected (skill/path-matches-glob-clj? p g)
              via-skill (skill/path-matches-glob? p g)
              via-ffi (bsp/path-matches-glob? p g)]
          (is (= expected via-skill) (str "skill/path-matches-glob? mismatch for " (pr-str [p g])))
          (is (= expected via-ffi) (str "blood-skill-parse/path-matches-glob? mismatch for " (pr-str [p g]))))))

    (testing "100% parity across synthetic valid & invalid SKILL.md cases (including ex-info)"
      (doseq [raw synthetic-skills]
        (let [expected (capture-parse skill/parse-skill-clj raw)
              via-skill (capture-parse skill/parse-skill raw)
              via-ffi (capture-parse bsp/parse-skill raw)]
          (is (= expected via-skill) (str "skill/parse-skill mismatch for: " (pr-str (subs raw 0 (min 60 (count raw))))))
          (is (= expected via-ffi) (str "blood-skill-parse/parse-skill mismatch for: " (pr-str (subs raw 0 (min 60 (count raw)))))))))

    (testing "overflow grow-and-retry (:capacity 16)"
      (let [raw (nth synthetic-skills 2)]
        (is (= (skill/parse-skill-clj raw)
               (bsp/parse-skill raw {:capacity 16})))))

    (testing "100% parity across every real SKILL.md on disk"
      (let [files (real-skill-files)]
        (is (pos? (count files)))
        (let [mismatches (atom 0)]
          (doseq [f files]
            (let [raw (slurp f)
                  expected (capture-parse skill/parse-skill-clj raw)
                  got (capture-parse skill/parse-skill raw)]
              (when-not (= expected got)
                (swap! mismatches inc)
                (is (= expected got) (str "real SKILL.md mismatch: " f)))))
          (println (format "blood_skill_parse real SKILL.md parity: %d files, mismatches=%d"
                           (count files) @mismatches))
          (is (zero? @mismatches)))))

    (testing "benchmark FFI vs Clojure for path-matches-glob? (500 calls) and parse-skill (100 calls)"
      (let [glob-pairs (vec (take 500 (cycle glob-cases)))
            _ (doseq [[p g] (take 20 glob-pairs)]
                (skill/path-matches-glob? p g)
                (skill/path-matches-glob-clj? p g))
            tg0 (System/nanoTime)
            _ (doseq [[p g] glob-pairs] (skill/path-matches-glob? p g))
            glob-ffi-ms (/ (- (System/nanoTime) tg0) 1e6)
            tg1 (System/nanoTime)
            _ (doseq [[p g] glob-pairs] (skill/path-matches-glob-clj? p g))
            glob-clj-ms (/ (- (System/nanoTime) tg1) 1e6)
            glob-speedup (/ glob-clj-ms (max 0.001 glob-ffi-ms))

            real-raws (->> (real-skill-files) (take 20) (mapv slurp))
            parse-inputs (vec (take 100 (cycle (if (seq real-raws) real-raws [(nth synthetic-skills 2)]))))
            _ (doseq [r (take 5 parse-inputs)]
                (capture-parse skill/parse-skill r)
                (capture-parse skill/parse-skill-clj r))
            tp0 (System/nanoTime)
            _ (doseq [r parse-inputs] (capture-parse skill/parse-skill r))
            parse-ffi-ms (/ (- (System/nanoTime) tp0) 1e6)
            tp1 (System/nanoTime)
            _ (doseq [r parse-inputs] (capture-parse skill/parse-skill-clj r))
            parse-clj-ms (/ (- (System/nanoTime) tp1) 1e6)
            parse-speedup (/ parse-clj-ms (max 0.001 parse-ffi-ms))]
        (println (format "blood_skill_glob_match (500 calls): FFI=%.2fms (%.3fms/call) vs CLJ=%.2fms (%.3fms/call) -> %.2fx speedup"
                         glob-ffi-ms (/ glob-ffi-ms 500.0) glob-clj-ms (/ glob-clj-ms 500.0) glob-speedup))
        (println (format "blood_skill_parse (100 calls): FFI=%.2fms (%.3fms/call) vs CLJ=%.2fms (%.3fms/call) -> %.2fx speedup"
                         parse-ffi-ms (/ parse-ffi-ms 100.0) parse-clj-ms (/ parse-clj-ms 100.0) parse-speedup))
        (is (pos? glob-ffi-ms))
        (is (pos? parse-ffi-ms))))))
