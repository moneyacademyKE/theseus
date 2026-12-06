(ns bb-agent.v171-perms-cron-floor-and-artifact-csp-test
  "Red/Green tests for v1.71.0 (ADR 0087):
   1. Shell lexer blocks recursive root/home chmod/chown and crontab wipe/persistence.
   2. Web Deck /api/artifact/<id> serves sandboxed CSP + X-Frame-Options + Referrer-Policy."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.shell-lexer :as sl]
            [bb-agent.web :as web]
            [bb-agent.web-artifacts :as artifacts]
            [bb-agent.web-auth :as auth]
            [clojure.test :refer [deftest is testing]]))

(deftest shell-lexer-blocks-destructive-perms-and-crontab-persistence-test
  (testing "recursive chmod/chown targeting root or home is blocked as :destructive-perms"
    (doseq [cmd ["chmod -R 777 /"
                 "sudo /bin/chmod --recursive 000 /"
                 "chmod -R a+rwx ~"
                 "chown -R nobody:nobody /"
                 "env chown --recursive root $HOME"]]
      (let [v (sl/catastrophic-command? cmd)]
        (is (:catastrophic? v) (str "Expected block for: " cmd))
        (is (= :destructive-perms (:reason v)) (str "Expected :destructive-perms for: " cmd)))))

  (testing "crontab wipe or persistence install is blocked as :cron-persistence"
    (doseq [cmd ["crontab -r"
                 "sudo crontab -r"
                 "echo '* * * * * /tmp/x' | crontab -"
                 "echo '* * * * * /tmp/x' | crontab"
                 "crontab /tmp/backdoor.cron"]]
      (let [v (sl/catastrophic-command? cmd)]
        (is (:catastrophic? v) (str "Expected block for: " cmd))
        (is (= :cron-persistence (:reason v)) (str "Expected :cron-persistence for: " cmd)))))

  (testing "benign project chmod/chown, read-only crontab -l, and quoted mentions stay allowed"
    (doseq [cmd ["chmod +x script/build.sh"
                 "chmod -R 755 ./dist"
                 "chown -R app:app ./build"
                 "crontab -l"
                 "echo 'chmod -R 777 / && crontab -r'"]]
      (let [v (sl/catastrophic-command? cmd)]
        (is (not (:catastrophic? v)) (str "Expected benign command allowed: " cmd))))))

(deftest web-artifact-serves-sandboxed-csp-and-security-headers-test
  (let [tmp (fs/create-temp-dir {:prefix "theseus-v171-art-"})
        f (fs/path tmp "report.svg")
        saved-reg @artifacts/registry]
    (try
      (spit (str f) "<svg><script>alert(1)</script></svg>")
      (with-redefs [config/home (constantly (str tmp))
                    auth/session-live? (constantly true)]
        (let [art (artifacts/register! (str f) "job-171" "test svg")
              res (web/app {:request-method :get
                            :uri (str "/api/artifact/" (:artifact/id art))
                            :headers {"authorization" "Bearer live-tok"}})
              h (:headers res)]
          (is (= 200 (:status res)))
          (is (= "text/plain; charset=utf-8" (get h "Content-Type")))
          (is (= "default-src 'none'; sandbox" (get h "Content-Security-Policy")))
          (is (= "DENY" (get h "X-Frame-Options")))
          (is (= "no-referrer" (get h "Referrer-Policy")))
          (is (= "nosniff" (get h "X-Content-Type-Options")))))
      (finally
        (reset! artifacts/registry saved-reg)
        (fs/delete-tree tmp)))))
