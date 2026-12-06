(ns bb-agent.v168-ansi-osc-sanitization-and-web-csrf-test
  "Red/Green tests for v1.68.0 (ADR 0084):
   1. Unconditional ANSI CSI, OSC (BEL & ST), and C0 control-char stripping on shell outputs.
   2. Web Deck cross-origin / Sec-Fetch-Site CSRF guard on state-changing HTTP routes."
  (:require [bb-agent.aci :as aci]
            [bb-agent.autonomy-wiring :as aw]
            [bb-agent.web :as web]
            [bb-agent.web-http :as whttp]
            [clojure.test :refer [deftest is testing]]))

(deftest aci-strip-ansi-removes-csi-osc-and-c0-preserving-whitespace-test
  (testing "strips CSI colors/cursor, OSC-52/OSC-8 (BEL and ST), and C0 control chars while keeping tabs/newlines"
    (let [raw (str "\u001b[31mFAIL\u001b[0m"
                   "\u001b]52;c;c2VjcmV0\u0007"
                   "\u001b]8;;https://evil.example\u001b\\click\u001b]8;;\u001b\\"
                   "\tline1\n"
                   "\u0000\u0007\u0008\u007fline2\r\n")]
      (is (= "FAILclick\tline1\nline2\r\n" (aci/strip-ansi raw)))))

  (testing "post-tool-pipeline unconditionally sanitizes short shell stdout & stderr (< 4000 chars)"
    (let [res (aw/post-tool-pipeline
               {:tool/name "shell" :tool/args {:cmd "echo hi"}}
               {:status :ok
                :exit/code 0
                :stdout "\u001b[32mOK\u001b[0m\u001b]0;pwned-title\u0007\u0008!"
                :stderr "\u001b[31mWARN\u001b[0m\u001b]52;c;abc\u001b\\"}
               {:hooks/enabled? false})]
      (is (= "OK!" (:stdout res)))
      (is (= "WARN" (:stderr res))))))

(deftest web-deck-cross-origin-mutation-csrf-guard-test
  (testing "web-http/cross-origin-mutation? blocks cross-site & mismatched Origin on mutations"
    (is (true? (whttp/cross-origin-mutation?
                {:request-method :post
                 :headers {"host" "127.0.0.1:8787"
                           "origin" "https://evil.example"}})))
    (is (true? (whttp/cross-origin-mutation?
                {:request-method :post
                 :headers {"host" "127.0.0.1:8787"
                           "origin" "null"}})))
    (is (true? (whttp/cross-origin-mutation?
                {:request-method :put
                 :headers {"host" "127.0.0.1:8787"
                           "sec-fetch-site" "cross-site"}})))
    (is (true? (whttp/cross-origin-mutation?
                {:request-method :delete
                 :headers {"host" "deck.example.com"
                           "origin" "https://attacker.example.com"}}))))

  (testing "same-origin browsers, Cloudflare Tunnel X-Forwarded-Host, GETs, and non-browser clients pass"
    (is (false? (whttp/cross-origin-mutation?
                 {:request-method :post
                  :headers {"host" "127.0.0.1:8787"
                            "origin" "http://127.0.0.1:8787"
                            "sec-fetch-site" "same-origin"}})))
    (is (false? (whttp/cross-origin-mutation?
                 {:request-method :post
                  :headers {"host" "127.0.0.1:8787"
                            "x-forwarded-host" "deck.example.com"
                            "origin" "https://deck.example.com"
                            "sec-fetch-site" "same-origin"}})))
    (is (false? (whttp/cross-origin-mutation?
                 {:request-method :post
                  :headers {"host" "127.0.0.1:8787"}})))
    (is (false? (whttp/cross-origin-mutation?
                 {:request-method :get
                  :headers {"host" "127.0.0.1:8787"
                            "origin" "https://evil.example"
                            "sec-fetch-site" "cross-site"}}))))

  (testing "live web/app rejects cross-origin POST /api/login with 403 before auth"
    (let [res (web/app {:request-method :post
                        :uri "/api/login"
                        :headers {"host" "127.0.0.1:8787"
                                  "origin" "https://evil.example"}
                        :body "{\"password\":\"guess\"}"})]
      (is (= 403 (:status res))))))
