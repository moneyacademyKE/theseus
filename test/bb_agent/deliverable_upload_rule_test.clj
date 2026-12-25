(ns bb-agent.deliverable-upload-rule-test
  "Owner directive 2026-12-25: every .md file generated while working through a
   task is uploaded to the chat in the same turn. The rule lives in prose on four
   surfaces, so like class-of-defect-rule-test this is a presence guard written as
   predicates over *text*, each exercised twice: true on the live file, false on
   the same text with the clause deleted."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- nws [s] (str/replace s #"\s+" " "))
(defn- brain-file [rel] (str (fs/path (config/home) "brain" rel)))

(defn soul-carries-rule? [text]
  (let [t (nws text)]
    (and (str/includes? t "every `.md` file you generate while working through a task gets uploaded")
         (str/includes? t "a path on disk is invisible"))))

(defn owner-carries-rule? [text]
  (let [t (nws text)]
    (and (str/includes? t "`.md` file you generate while working through a task is uploaded alongside the reply")
         (not (str/includes? t "never replace an inline reply with an attachment unless asked for a file")))))

(defn delivery-carries-rule? [text]
  (let [t (nws text)]
    (and (str/includes? t "Any `.md` file you generate while working through a task")
         (str/includes? t "MUST be uploaded via `telegram_send_file`")
         (str/includes? t "Two exemptions only")
         (str/includes? t "never replaces the inline answer"))))

(defn discipline-carries-rule? [text]
  (when-let [section (re-find #"(?ms)^## 16\..*?(?=^## |\z)" text)]
    (let [t (nws section)]
      (and (str/includes? t "any `.md` file generated while working through a task")
           (str/includes? t "is uploaded via `telegram_send_file`")
           (str/includes? t "Two exemptions only")))))

(deftest soul-carries-the-upload-rule
  (let [p (brain-file "00-soul.md")]
    (when (fs/exists? p)
      (let [text (slurp p)
            reverted (str/replace text #"every `\.md` file you generate[^.]*\." "only attach when asked.")]
        (is (soul-carries-rule? text))
        (testing "absence gate: reverting the clause turns the check red"
          (is (not (soul-carries-rule? reverted))))))))

(deftest owner-file-drops-the-only-when-asked-limit
  (let [p (brain-file "20-owner.md")]
    (when (fs/exists? p)
      (let [text (slurp p)
            mutated (str/replace text "is uploaded alongside the reply" "unless asked for a file")]
        (is (owner-carries-rule? text))
        (testing "absence gate: the old 'unless asked' phrasing turns it red"
          (is (not (owner-carries-rule? mutated))))))))

(deftest telegram-delivery-owns-the-rule
  (let [p (brain-file "knowledge/telegram-delivery.md")]
    (when (fs/exists? p)
      (let [text (slurp p)
            weakened (str/replace text "MUST be uploaded" "may be uploaded")]
        (is (delivery-carries-rule? text))
        (testing "absence gate: weakening the MUST clause turns it red"
          (is (not (delivery-carries-rule? weakened))))))))

(deftest execution-discipline-16-owns-the-rule
  (let [p (brain-file "knowledge/execution-discipline.md")]
    (when (fs/exists? p)
      (let [text (slurp p)
            gutted (str/replace text #"(?ms)^## 16\..*" "")]
        (is (discipline-carries-rule? text))
        (testing "absence gate: deleting section 16 turns it red"
          (is (not (discipline-carries-rule? gutted))))))))
