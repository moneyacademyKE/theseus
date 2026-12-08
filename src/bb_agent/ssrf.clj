(ns bb-agent.ssrf
  "Multi-record DNS SSRF resolution helper (ADR 0120).
   Validates lexical SSRF, rejects `.local`/`.internal` hostnames, and checks
   every IP returned by `InetAddress/getAllByName` so split-record DNS and
   rebinding aliases cannot bypass SSRF."
  (:require [clojure.string :as str]))

(defn resolve-host-ips
  "Resolve all DNS A/AAAA host-address strings for `host`."
  [host]
  (mapv #(.getHostAddress ^java.net.InetAddress %)
        (java.net.InetAddress/getAllByName (str host))))

(defn- ip-literal-url [ip]
  (if (str/includes? (str ip) ":")
    (str "https://[" ip "]/")
    (str "https://" ip "/")))

(defn check-resolved
  "Run lexical `lex-check-fn`, reject `.local`/`.internal`, and inspect every IP
   returned by `resolve-fn` when `host` is not already an IP literal."
  [lex-check-fn ip-literal? url
   {:keys [allow-localhost? resolve-fn fail-closed-on-dns-error?]
    :or {allow-localhost? false
         fail-closed-on-dns-error? false}}]
  (let [lex (lex-check-fn url {:allow-localhost? allow-localhost?})]
    (if-not (:allowed? lex)
      lex
      (let [host (str (:host lex))]
        (cond
          (or (str/ends-with? host ".local")
              (str/ends-with? host ".internal"))
          {:allowed? false
           :reason :internal-domain
           :detail (str "Blocked internal/mDNS host `" host "`")}

          (ip-literal? host)
          lex

          :else
          (let [resolver (or resolve-fn resolve-host-ips)
                resolved (try
                           {:ok? true :ips (vec (resolver host))}
                           (catch Exception e
                             {:ok? false :error (or (.getMessage e) (str (class e)))}))]
            (if-not (:ok? resolved)
              (if fail-closed-on-dns-error?
                {:allowed? false
                 :reason :dns-resolution-failed
                 :detail (str "DNS resolution failed for `" host "`: " (:error resolved))}
                lex)
              (if-let [bad (some (fn [ip]
                                   (let [chk (lex-check-fn (ip-literal-url ip)
                                                           {:allow-localhost? allow-localhost?})]
                                     (when-not (:allowed? chk)
                                       {:ip ip :chk chk})))
                                 (:ips resolved))]
                {:allowed? false
                 :reason (keyword (str "resolved-" (name (or (get-in bad [:chk :reason]) :blocked))))
                 :resolved-ip (:ip bad)
                 :detail (str "Blocked host `" host "` resolving to disallowed IP `" (:ip bad) "`")}
                (assoc lex :resolved-ips (:ips resolved))))))))))
