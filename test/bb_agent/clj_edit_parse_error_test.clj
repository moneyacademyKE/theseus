(ns bb-agent.clj-edit-parse-error-test
  "A Clojure snippet that fails to parse must lose no diagnosis: the
   rejection names the line and the column, and shows the source."
  (:require [bb-agent.clj-edit :as clj-edit]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest unbalanced-form-rejection-names-line-and-column-test
  (let [res (clj-edit/apply-structural-edit
             "(defn alpha [] 1)\n"
             {:op :replace-form :symbol "alpha" :form "(defn alpha [] "})
        err (str (:error res))]
    (is (false? (:ok? res)) "an unbalanced :form must be refused")
    (is (str/includes? err "line")
        (str "the rejection must name a line, got: " err))
    (is (str/includes? err "col")
        (str "the rejection must name a column, got: " err))))

(deftest unreadable-source-rejection-names-line-and-column-test
  (let [res (clj-edit/apply-structural-edit
             "(defn alpha [] \n"
             {:op :list-forms})
        err (str (:error res))]
    (is (false? (:ok? res)) "an unreadable source must be refused")
    (is (str/includes? err "line")
        (str "the rejection must name a line, got: " err))
    (is (str/includes? err "col")
        (str "the rejection must name a column, got: " err))))
