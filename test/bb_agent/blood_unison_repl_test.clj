(ns bb-agent.blood-unison-repl-test
  (:require [babashka.fs :as fs]
            [bb-agent.blood-unison-repl :as repl]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private missing-bin "/nonexistent/bloodunison-repl-not-here")

(defn- make-mock-repl-bin
  "Create a tiny executable Babashka script that speaks the `bloodunison repl --json`
  NDJSON protocol, maintaining stateful `(define name val)` bindings across lines."
  []
  (let [f (fs/create-temp-file {:prefix "mock-bloodunison-repl" :suffix ".bb"})
        script (str "#!/usr/bin/env bb\n"
                    "(require '[cheshire.core :as json] '[clojure.string :as str])\n"
                    "(let [env (atom {})]\n"
                    "  (loop []\n"
                    "    (when-let [line (read-line)]\n"
                    "      (let [t (str/trim line)]\n"
                    "        (cond\n"
                    "          (str/blank? t) nil\n"
                    "          (str/starts-with? t \"(define \")\n"
                    "          (let [[_ k v] (re-matches #\"\\(define\\s+(\\S+)\\s+(.+)\\)\" t)]\n"
                    "            (swap! env assoc k v)\n"
                    "            (println (json/generate-string\n"
                    "                      {:ok true :kind \"define\" :output k :type \"Unit\" :hash \"h-def\" :error nil})))\n"
                    "          (contains? @env t)\n"
                    "          (println (json/generate-string\n"
                    "                    {:ok true :kind \"eval\" :output (get @env t) :type \"Int\" :hash \"h-val\" :error nil}))\n"
                    "          (= t \"(boom)\")\n"
                    "          (println (json/generate-string\n"
                    "                    {:ok false :kind \"error\" :output nil :type nil :hash nil :error \"boom\"}))\n"
                    "          :else\n"
                    "          (println (json/generate-string\n"
                    "                    {:ok true :kind \"eval\" :output (str \"echo:\" t) :type \"Text\" :hash \"h-echo\" :error nil})))\n"
                    "        (flush)\n"
                    "        (recur)))))\n")]
    (spit (str f) script)
    (fs/set-posix-file-permissions f "rwxr-xr-x")
    (str f)))

(defn- make-sh-stub [body]
  (let [f (fs/create-temp-file {:prefix "stub-bloodunison" :suffix ".sh"})]
    (spit (str f) (str "#!/bin/sh\n" body "\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x")
    (str f)))

(deftest resolve-bin-test
  (testing "explicit :bin wins over env and default"
    (is (= "/custom/bloodunison"
           (repl/resolve-bin {:bin "/custom/bloodunison"
                              :env {"BLOODUNISON_BIN" "/env/bloodunison"}}))))
  (testing "$BLOODUNISON_BIN used when :bin absent or blank"
    (is (= "/env/bloodunison"
           (repl/resolve-bin {:env {"BLOODUNISON_BIN" "/env/bloodunison"}})))
    (is (= "/env/bloodunison"
           (repl/resolve-bin {:bin "   "
                              :env {"BLOODUNISON_BIN" "/env/bloodunison"}}))))
  (testing "falls back to ~/.local/bin/bloodunison"
    (is (= (repl/default-bin) (repl/resolve-bin {:env {}})))
    (is (str/ends-with? (repl/default-bin) "/.local/bin/bloodunison"))))

(deftest available?-test
  (is (false? (repl/available? {:bin missing-bin})))
  (is (true? (repl/available? {:bin (make-sh-stub "exit 0")}))))

(deftest parse-ndjson-lines-test
  (testing "parses valid NDJSON lines and skips blanks"
    (let [raw (str "{\"ok\":true,\"kind\":\"define\",\"output\":\"x\",\"type\":\"Unit\",\"hash\":\"abc\"}\n"
                   "\n"
                   "{\"ok\":true,\"kind\":\"eval\",\"output\":\"42\",\"type\":\"Int\",\"hash\":\"def\"}\n"
                   "{\"ok\":false,\"kind\":\"error\",\"error\":\"unbound y\"}\n")
          parsed (repl/parse-ndjson-lines raw)]
      (is (= 3 (count parsed)))
      (is (= {:ok true :kind "define" :output "x" :type "Unit" :hash "abc" :error nil}
             (nth parsed 0)))
      (is (= {:ok true :kind "eval" :output "42" :type "Int" :hash "def" :error nil}
             (nth parsed 1)))
      (is (= {:ok false :kind "error" :output nil :type nil :hash nil :error "unbound y"}
             (nth parsed 2)))))
  (testing "handles empty/blank input cleanly"
    (is (= [] (repl/parse-ndjson-lines "")))
    (is (= [] (repl/parse-ndjson-lines nil)))
    (is (= [] (repl/parse-ndjson-lines "   \n\n  "))))
  (testing "turns malformed JSON into structured parse-error map"
    (let [[r] (repl/parse-ndjson-lines "{not-json")]
      (is (false? (:ok r)))
      (is (= "parse-error" (:kind r)))
      (is (string? (:error r))))))

(deftest missing-binary-error-path-test
  (testing "eval-session! degrades cleanly when binary is missing"
    (let [r (repl/eval-session! ["(+ 1 2)"] {:bin missing-bin})]
      (is (false? (:ok? r)))
      (is (= :bloodunison (:engine r)))
      (is (= :binary-missing (:error r)))
      (is (= [] (:results r)))
      (is (= missing-bin (:bin r)))))
  (testing "start-repl! degrades cleanly when binary is missing"
    (let [s (repl/start-repl! {:bin missing-bin})]
      (is (false? (:ok? s)))
      (is (= :bloodunison (:engine s)))
      (is (= :binary-missing (:error s)))
      (is (= missing-bin (:bin s)))
      (testing "send-line! on a failed session returns :session-closed"
        (let [resp (repl/send-line! s "(+ 1 2)")]
          (is (false? (:ok? resp)))
          (is (= :session-closed (:error resp))))))))

(deftest eval-session!-mock-test
  (let [bin (make-mock-repl-bin)]
    (testing "batch evaluation preserves state across lines"
      (let [r (repl/eval-session! ["(define x 42)" "x" "(+ 1 2)"] {:bin bin})]
        (is (true? (:ok? r)))
        (is (= :bloodunison (:engine r)))
        (is (= 3 (count (:results r))))
        (is (= "x" (:output (nth (:results r) 0))))
        (is (= "42" (:output (nth (:results r) 1))))
        (is (= "echo:(+ 1 2)" (:output (nth (:results r) 2))))))
    (testing "nonzero exit returns structured error"
      (let [bad (make-sh-stub "echo failed >&2; exit 2")
            r (repl/eval-session! ["1"] {:bin bad})]
        (is (false? (:ok? r)))
        (is (= :nonzero-exit (:error r)))
        (is (= 2 (:exit r)))))
    (testing "timeout bounds a hung process"
      (let [slow (make-sh-stub "sleep 5")
            r (repl/eval-session! ["1"] {:bin slow :timeout-ms 250})]
        (is (false? (:ok? r)))
        (is (= :timeout (:error r)))))))

(deftest persistent-repl-round-trip-test
  (let [bin (make-mock-repl-bin)
        session (repl/start-repl! {:bin bin :timeout-ms 5000})]
    (is (true? (:ok? session)))
    (is (= :bloodunison (:engine session)))
    (try
      (testing "define persists across subsequent send-line! calls"
        (let [r1 (repl/send-line! session "(define answer 99)")
              r2 (repl/send-line! session "answer")
              r3 (repl/send-line! session "(boom)")]
          (is (true? (:ok? r1)))
          (is (= "define" (:kind r1)))
          (is (= "answer" (:output r1)))
          (is (true? (:ok? r2)))
          (is (= "eval" (:kind r2)))
          (is (= "99" (:output r2)))
          (is (= "99" (get-in r2 [:result :output])))
          (is (false? (:ok? r3)))
          (is (= "error" (:kind r3)))
          (is (= "boom" (:error r3)))))
      (finally
        (let [stopped (repl/stop-repl! session)]
          (is (true? (:ok? stopped)))
          (is (true? (:stopped? stopped))))))
    (testing "stop-repl! is idempotent and send-line! after stop reports :session-closed"
      (let [again (repl/stop-repl! session)
            after (repl/send-line! session "answer")]
        (is (true? (:already-stopped? again)))
        (is (false? (:ok? after)))
        (is (= :session-closed (:error after)))))))
