(ns bb-agent.blood-marrow-nrepl-test
  (:require [babashka.fs :as fs]
            [bb-agent.blood-marrow-nrepl :as nrepl]
            [bb-agent.test-support :as sup]
            [bencode.core :as bencode]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import [java.io PushbackInputStream]
           [java.net ConnectException InetSocketAddress Socket]
           [java.nio.charset StandardCharsets]))

(defn- decode-bencode [x]
  (cond
    (bytes? x) (String. ^bytes x StandardCharsets/UTF_8)
    (map? x) (into {} (map (fn [[k v]] [(decode-bencode k) (decode-bencode v)])) x)
    (sequential? x) (mapv decode-bencode x)
    :else x))

(defn- rpc! [^PushbackInputStream in out req]
  (bencode/write-bencode out req)
  (.flush out)
  (decode-bencode (bencode/read-bencode in)))

(deftest split-forms-handles-multiline-comments-and-multiple-forms
  (testing "single form"
    (is (= ["(+ 1 2)"] (nrepl/split-forms "(+ 1 2)"))))
  (testing "multi-line balanced form collapsed to one line"
    (is (= ["(define sq   (lam (x)     (* x x)))"]
           (nrepl/split-forms "(define sq\n  (lam (x)\n    (* x x)))"))))
  (testing "multiple top-level forms and comments"
    (is (= ["(define a 1)" "(+ a 2)"]
           (nrepl/split-forms "; leading comment\n(define a 1)\n; mid comment\n(+ a 2)\n"))))
  (testing "blank input returns empty vector"
    (is (= [] (nrepl/split-forms "   \n  ")))))

(deftest nrepl-tcp-round-trip-ops
  (sup/live (nrepl/available?)
    (let [tmp-dir (str (fs/create-temp-dir {:prefix "marrow-nrepl-test-"}))
          port-file (str (fs/path tmp-dir ".marrow-nrepl-port"))
          bu-file (str (fs/path tmp-dir "helper.bu"))
          srv (nrepl/start! {:port 0 :port-file port-file})]
      (try
        (testing "server starts on ephemeral port and writes port-file"
          (is (= "127.0.0.1" (:host srv)))
          (is (pos? (:port srv)))
          (is (fs/exists? port-file))
          (is (= (str (:port srv)) (str/trim (slurp port-file)))))

        (with-open [sock (Socket.)]
          (.connect sock (InetSocketAddress. "127.0.0.1" (int (:port srv))) 2000)
          (.setSoTimeout sock 5000)
          (let [in (PushbackInputStream. (.getInputStream sock))
                out (.getOutputStream sock)]

            (testing "describe advertises supported ops and marrow version"
              (let [resp (rpc! in out {"op" "describe" "id" "d1"})]
                (is (= "d1" (get resp "id")))
                (is (= ["done"] (get resp "status")))
                (is (= #{"clone" "close" "describe" "eval" "info" "load-file" "completions"}
                       (set (keys (get resp "ops")))))
                (is (string? (get-in resp ["versions" "marrow" "version-string"])))))

            (let [clone-resp (rpc! in out {"op" "clone" "id" "c1"})
                  sid (get clone-resp "new-session")]
              (testing "clone allocates a new Marrow session UUID"
                (is (= "c1" (get clone-resp "id")))
                (is (string? sid))
                (is (not (str/blank? sid)))
                (is (= ["done"] (get clone-resp "status"))))

              (testing "eval persists definitions across requests in the same session"
                (let [def-resp (rpc! in out {"op" "eval"
                                             "id" "e1"
                                             "session" sid
                                             "code" "(define sq (lam (x) (* x x)))"})
                      call-resp (rpc! in out {"op" "eval"
                                              "id" "e2"
                                              "session" sid
                                              "code" "(sq 7)"})]
                  (is (= ["done"] (get def-resp "status")))
                  (is (str/includes? (get def-resp "value") "sq"))
                  (is (= ["done"] (get call-resp "status")))
                  (is (= "49" (get call-resp "value")))))

              (testing "info returns :doc metadata for defined symbol"
                (let [info-resp (rpc! in out {"op" "info"
                                              "id" "i1"
                                              "session" sid
                                              "sym" "sq"})]
                  (is (= "i1" (get info-resp "id")))
                  (is (= "sq" (get info-resp "name")))
                  (is (= ["done"] (get info-resp "status")))
                  (is (str/includes? (get info-resp "doc") "sq :"))))

              (testing "completions returns matching session vars"
                (let [comp-resp (rpc! in out {"op" "completions"
                                              "id" "k1"
                                              "session" sid
                                              "prefix" "sq"})]
                  (is (= ["done"] (get comp-resp "status")))
                  (is (some #(= {"candidate" "sq" "type" "var"} %)
                            (get comp-resp "completions")))))

              (testing "load-file loads a .bu file into the session"
                (spit bu-file "(define triple (lam (x) (* x 3)))\n")
                (let [lf-resp (rpc! in out {"op" "load-file"
                                            "id" "l1"
                                            "session" sid
                                            "file-path" bu-file})
                      call-resp (rpc! in out {"op" "eval"
                                              "id" "l2"
                                              "session" sid
                                              "code" "(triple 9)"})]
                  (is (= ["done"] (get lf-resp "status")))
                  (is (= "27" (get call-resp "value")))))

              (testing "eval error reports eval-error status and marrow.error ex"
                (let [err-resp (rpc! in out {"op" "eval"
                                             "id" "e3"
                                             "session" sid
                                             "code" "(nonexistent-fn-xyz 1)"})]
                  (is (= "e3" (get err-resp "id")))
                  (is (= "marrow.error" (get err-resp "ex")))
                  (is (contains? (set (get err-resp "status")) "eval-error"))
                  (is (contains? (set (get err-resp "status")) "done"))
                  (is (not (str/blank? (get err-resp "err"))))))

              (testing "close terminates the session"
                (let [close-resp (rpc! in out {"op" "close" "id" "x1" "session" sid})
                      after-resp (rpc! in out {"op" "eval" "id" "x2" "session" sid "code" "(sq 2)"})]
                  (is (= ["done"] (get close-resp "status")))
                  (is (contains? (set (get after-resp "status")) "unknown-session")))))))

        (finally
          ((:stop! srv))
          (testing "stop! removes port-file and closes listening socket"
            (is (not (fs/exists? port-file)))
            (is (thrown? ConnectException
                         (with-open [s (Socket.)]
                           (.connect s (InetSocketAddress. "127.0.0.1" (int (:port srv))) 500)))))
          (fs/delete-tree tmp-dir))))))
