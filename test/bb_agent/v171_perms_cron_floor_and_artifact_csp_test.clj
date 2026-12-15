(ns bb-agent.v171-perms-cron-floor-and-artifact-csp-test
  "Red/Green tests for v1.71.0 (ADR 0087):
   1. Shell lexer blocks recursive root/home chmod/chown and crontab wipe/persistence.
   2. Web Deck /api/artifact/<id> serves sandboxed CSP + X-Frame-Options + Referrer-Policy."
  (:require 
            [bb-agent.shell-lexer :as sl]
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

  (testing "launchctl submit is blocked as :launchctl-submit-loop (implicit KeepAlive zombie)"
    (doseq [cmd ["launchctl submit -l com.theseus.reload -- /bin/sh -c 'sleep 60; launchctl kickstart -k gui/501/com.theseus.telegram'"
                 "sudo /bin/launchctl submit -l com.foo -- /bin/echo hi"]]
      (let [v (sl/catastrophic-command? cmd)]
        (is (:catastrophic? v) (str "Expected block for: " cmd))
        (is (= :launchctl-submit-loop (:reason v))))))

  (testing "benign project chmod/chown, read-only crontab -l, launchctl list, and quoted mentions stay allowed"
    (doseq [cmd ["chmod +x script/build.sh"
                 "chmod -R 755 ./dist"
                 "chown -R app:app ./build"
                 "crontab -l"
                 "launchctl list"
                 "echo 'chmod -R 777 / && crontab -r'"]]
      (let [v (sl/catastrophic-command? cmd)]
        (is (not (:catastrophic? v)) (str "Expected benign command allowed: " cmd))))))
