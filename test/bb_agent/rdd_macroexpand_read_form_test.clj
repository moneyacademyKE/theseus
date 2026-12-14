(ns bb-agent.rdd-macroexpand-read-form-test
  (:require [babashka.fs :as fs]
            [bb-agent.clj-edit :as clj-edit]
            [bb-agent.repl :as repl]
            [bb-agent.repl-session :as repl-session]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest clj-edit-read-form-reads-defn-and-rich-comment-block
  (let [src (str "(ns demo.core)\n\n"
                 ";; leading doc\n"
                 "(defn alpha [x]\n"
                 "  (+ x 1))\n\n"
                 "(defn beta [y]\n"
                 "  (* y 2))\n\n"
                 "(comment\n"
                 "  (alpha 41)\n"
                 "  (beta 21))\n")
        listed (clj-edit/apply-structural-edit src {:op :list-forms})
        r-fn (clj-edit/apply-structural-edit src {:op :read-form :symbol "alpha"})
        r-cmt (clj-edit/apply-structural-edit src {:op :read-form :symbol "comment"})
        r-miss (clj-edit/apply-structural-edit src {:op :read-form :symbol "nope"})]
    (is (true? (:ok? listed)))
    (is (some #(= "comment" (:name %)) (:forms listed)))
    (is (true? (:ok? r-fn)))
    (is (= "(defn alpha [x]\n  (+ x 1))" (:form r-fn)))
    (is (= 4 (get-in r-fn [:target :row])))
    (is (true? (:ok? r-cmt)))
    (is (str/includes? (:form r-cmt) "(alpha 41)"))
    (is (false? (:ok? r-miss)))))

(deftest clj-edit-tool-read-form-is-readonly
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-clj-rf-"}))
        f (str (fs/path tmp "sample.clj"))
        body "(ns sample)\n(defn hi [] :ok)\n"]
    (try
      (spit f body)
      (let [res (clj-edit/clj-edit! {:path f :op "read_form" :symbol "hi" :cwd tmp})]
        (is (= :ok (:status res)))
        (is (= :read-form (:op res)))
        (is (= "(defn hi [] :ok)" (:form res)))
        (is (= body (slurp f))))
      (finally
        (fs/delete-tree tmp)))))

(deftest repl-inspect-macroexpand-handles-core-cold-ns-and-malformed-input
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-rdd-mexp-"}))
        sf (fs/path tmp "src" "mexp" "m.clj")]
    (try
      (fs/create-dirs (fs/parent sf))
      (spit (str (fs/path tmp "bb.edn")) (pr-str {:paths ["src"]}))
      (spit (str sf) "(ns mexp.m)\n(defmacro twice [x] `(+ ~x ~x))\n")
      (let [r1 (repl/run-repl-tool! {:action "inspect" :kind "macroexpand-1"
                                     :target "(when true :yes)" :cwd tmp :session/id "mexp-1"})
            r2 (repl/run-repl-tool! {:action "inspect" :kind "macroexpand"
                                     :target "(mexp.m/twice 21)" :cwd tmp :session/id "mexp-1"})
            bad (repl/run-repl-tool! {:action "inspect" :kind "macroexpand-1"
                                      :target "(when true" :cwd tmp :session/id "mexp-1"})]
        (is (= :ok (:status r1)))
        (is (str/includes? (str (:value r1)) "(if true (do :yes))"))
        (is (= :ok (:status r2)))
        (is (str/includes? (str (:value r2)) "+ 21 21"))
        (is (= :error (:status bad))))
      (finally
        (repl-session/stop-server! tmp)
        (fs/delete-tree tmp)))))
