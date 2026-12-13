(ns bb-agent.clean-test
  "Behavioural spec for the build/ pruner.

  The pure plan is checked as data; the CLI is checked against a real temporary
  build directory, because the thing that can actually destroy a release
  artifact is the moving, not the arithmetic."
  (:require [babashka.fs :as fs]
            [clojure.test :as t :refer [deftest is testing]]
            [bb-agent.clean :as clean]))

(defn- artifact [name] {:name name :bytes 100})

(defn- names [files] (mapv :name files))

(deftest keeps-the-newest-two-versions-by-default
  (let [d (clean/plan [(artifact "theseus-v1.111.0-macos-arm64.tar.gz")
                       (artifact "theseus-v1.110.0-macos-arm64.tar.gz")
                       (artifact "theseus-v1.109.0-macos-arm64.tar.gz")
                       (artifact "theseus-v1.108.0-macos-arm64.tar.gz")]
                      "v1.111.0" {})]
    (testing "current tag plus its predecessor stay"
      (is (= ["theseus-v1.111.0-macos-arm64.tar.gz" "theseus-v1.110.0-macos-arm64.tar.gz"]
             (names (:keep d)))))
    (testing "older releases park"
      (is (= ["theseus-v1.109.0-macos-arm64.tar.gz" "theseus-v1.108.0-macos-arm64.tar.gz"]
             (names (:park d)))))
    (testing "the parked bytes are accounted for"
      (is (= 200 (:park-bytes d))))))

(deftest keep-n-counts-from-the-newest-present
  (let [files [(artifact "theseus-v1.111.0-a.zip") (artifact "theseus-v1.110.0-a.zip")
               (artifact "theseus-v1.109.0-a.zip")]
        d (clean/plan files "v1.111.0" {:keep 3})]
    (is (= 3 (count (:keep d))))
    (is (empty? (:park d)))))

(deftest unversioned-files-are-never-parked
  (let [d (clean/plan [(artifact "pod-babashka-go-sqlite3")
                       (artifact "theseus-v1.111.0-a.zip")
                       (artifact "theseus-v1.100.0-a.zip")
                       (artifact "theseus-v1.99.0-a.zip")]
                      "v1.111.0" {:keep 1})]
    (is (some #{"pod-babashka-go-sqlite3"} (names (:keep d)))
        "a file with no version is toolchain, not a stale release")
    (is (= ["theseus-v1.100.0-a.zip" "theseus-v1.99.0-a.zip"] (names (:park d))))))

(deftest the-current-version-is-kept-even-at-keep-1
  (let [d (clean/plan [(artifact "theseus-v1.111.0-a.zip")
                       (artifact "theseus-v1.110.0-a.zip")]
                      "v1.110.0" {:keep 1})]
    (is (some #{"theseus-v1.110.0-a.zip"} (names (:keep d)))
        "a budget smaller than the history never prunes the tag you are on")))

(deftest ordering-is-numeric-not-lexical
  (let [d (clean/plan [(artifact "theseus-v1.99.0-a.zip")
                       (artifact "theseus-v1.100.0-a.zip")]
                      "v1.100.0" {:keep 1})]
    (is (= ["theseus-v1.100.0-a.zip"] (names (:keep d)))
        "1.100.0 outranks 1.99.0")))

(deftest the-tag-may-be-given-with-or-without-a-v
  (is (= (clean/plan [(artifact "theseus-v1.111.0-a.zip")] "v1.111.0" {})
         (clean/plan [(artifact "theseus-v1.111.0-a.zip")] "1.111.0" {}))))

(deftest an-empty-directory-plans-nothing
  (let [d (clean/plan [] "v1.111.0" {})]
    (is (= [] (:keep d)))
    (is (= [] (:park d)))
    (is (zero? (:park-bytes d)))))

(deftest plan-is-pure-and-repeatable
  (let [files [(artifact "theseus-v1.111.0-a.zip") (artifact "theseus-v1.108.0-a.zip")]]
    (is (= (clean/plan files "v1.111.0" {}) (clean/plan files "v1.111.0" {})))))

(defn- fixture!
  "A throwaway artifact directory shaped like the real thing: four versions plus
  one unversioned toolchain blob."
  []
  (let [root (fs/create-temp-dir {:prefix "bb-clean-"})
        build (fs/create-dirs (fs/file root "build"))]
    (doseq [n ["theseus-v1.111.0-macos-arm64.tar.gz"
               "theseus-v1.110.0-macos-arm64.tar.gz"
               "theseus-v1.109.0-macos-arm64.tar.gz"
               "theseus-v1.108.0-macos-arm64.tar.gz"
               "pod-babashka-go-sqlite3"]]
      (spit (str (fs/file build n)) "x"))
    root))

(defn- entry-names [dir]
  (set (map (comp str fs/file-name) (fs/list-dir dir))))

(deftest cli-parks-the-old-versions-and-keeps-the-rest
  (let [root (fixture!)
        code (clean/-main "--build-dir" (str (fs/file root "build"))
                          "--trash-dir" (str (fs/file root ".trash" "prune"))
                          "--current-tag" "v1.111.0" "--keep" "2")
        build (fs/file root "build")
        trash (fs/file root ".trash" "prune")]
    (is (zero? code))
    (is (= #{"theseus-v1.111.0-macos-arm64.tar.gz"
             "theseus-v1.110.0-macos-arm64.tar.gz"
             "pod-babashka-go-sqlite3"}
           (entry-names build)))
    (is (= #{"theseus-v1.109.0-macos-arm64.tar.gz"
             "theseus-v1.108.0-macos-arm64.tar.gz"
             "MANIFEST.md"}
           (entry-names trash)))
    (is (re-find #"theseus-v1\.109\.0-macos-arm64\.tar\.gz"
                 (slurp (str (fs/file trash "MANIFEST.md"))))
        "the trash records what it swallowed")))

(deftest cli-is-idempotent
  (let [root (fixture!)
        args ["--build-dir" (str (fs/file root "build"))
              "--trash-dir" (str (fs/file root ".trash" "prune"))
              "--current-tag" "v1.111.0" "--keep" "2"]]
    (is (zero? (apply clean/-main args)))
    (let [after-first (set (map str (fs/list-dir (fs/file root "build"))))]
      (is (zero? (apply clean/-main args)))
      (is (= after-first (set (map str (fs/list-dir (fs/file root "build")))))
          "a second run has nothing left to do"))))

(deftest dry-run-moves-nothing
  (let [root (fixture!)
        before (entry-names (fs/file root "build"))
        code (clean/-main "--dry-run"
                          "--build-dir" (str (fs/file root "build"))
                          "--trash-dir" (str (fs/file root ".trash" "prune"))
                          "--current-tag" "v1.111.0" "--keep" "2")]
    (is (zero? code))
    (is (= before (entry-names (fs/file root "build"))))
    (is (not (fs/exists? (fs/file root ".trash")))
        "a dry run does not even create the trash directory")))

(deftest a-missing-build-directory-is-not-an-error
  (let [root (fs/create-temp-dir {:prefix "bb-clean-empty-"})]
    (is (zero? (clean/-main "--build-dir" (str (fs/file root "build")))))))

(deftest an-unknown-flag-is-refused
  (is (= 2 (clean/-main "--pruge"))))

(when (= *file* (System/getProperty "babashka.file"))
  (let [{:keys [fail error]} (t/run-tests 'bb-agent.clean-test)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
