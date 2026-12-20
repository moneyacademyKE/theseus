(ns bb-agent.osc7501-test
  (:require [bb-agent.osc7501 :as osc]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import (java.io StringWriter)
           (java.nio.charset StandardCharsets)
           (java.util Base64)))

(deftest osc7501-encodes-states-base64-msg-and-respects-tty-gate
  (testing "encodes working with clamped progress and base64 UTF-8 msg"
    (let [s (osc/encode {:state :working :progress 142 :app "theseus" :msg "Run tests"})]
      (is (str/starts-with? s "\u001b]7501;state=working:progress=100:app=theseus:msg="))
      (is (str/ends-with? s "\u001b\\"))
      (let [b64 (second (re-find #"msg=([A-Za-z0-9+/=]+)" s))
            decoded (String. (.decode (Base64/getDecoder) b64) StandardCharsets/UTF_8)]
        (is (= "Run tests" decoded)))))
  (testing "encodes blocked with permission kind and rejects unknown states"
    (let [s (osc/encode {:state :blocked :kind :permission :app "theseus"})]
      (is (= "\u001b]7501;state=blocked:kind=permission:app=theseus\u001b\\" s)))
    (is (nil? (osc/encode {:state :bogus}))))
  (testing "respects TTY gate and writes cleanly to custom writer when forced"
    (is (false? (osc/enabled? nil false)))
    (is (true? (osc/enabled? nil true)))
    (is (false? (osc/enabled? "0" true)))
    (is (true? (osc/enabled? "1" false)))
    (let [sw (StringWriter.)]
      (osc/emit! {:state :done :app "theseus"} {:writer sw :force? true})
      (is (= "\u001b]7501;state=done:app=theseus\u001b\\" (str sw))))))
