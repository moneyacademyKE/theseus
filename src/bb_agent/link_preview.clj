(ns bb-agent.link-preview
  "SSRF-safe, taint-enveloped URL metadata pre-fetch for turn enrichment (v2.22.0, ADR 0223).

   Extracts up to 2 public http(s) URLs from a prompt, rejects private/loopback/
   link-local/metadata hosts before touching the network, fetches compact GitHub
   repo JSON or HTML `<title>`/`<meta description>` within 1500 ms, and wraps the
   result in `security/sanitize-untrusted-text`."
  (:require [babashka.http-client :as http]
            [bb-agent.security :as sec]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import (java.net URI)))

(def ^:private max-urls 2)
(def ^:private default-timeout-ms 1500)
(def ^:private max-html-chars 16384)
(def ^:private max-field-chars 220)

(def ^:private url-re
  #"https?://[^\s<>\"'()\[\]]+")

(defn extract-urls
  "Extract up to `max-urls` distinct http(s) URLs from `text`."
  [text]
  (->> (re-seq url-re (str (or text "")))
       (map #(str/replace % #"[.,;:!?]+$" ""))
       distinct
       (take max-urls)
       vec))

(defn- private-ipv4? [host]
  (when-let [[_ a b] (re-matches #"(\d{1,3})\.(\d{1,3})\.\d{1,3}\.\d{1,3}" host)]
    (let [o1 (Long/parseLong a) o2 (Long/parseLong b)]
      (or (= o1 0) (= o1 10) (= o1 127)
          (and (= o1 169) (= o2 254))
          (and (= o1 172) (<= 16 o2 31))
          (and (= o1 192) (= o2 168))
          (and (= o1 100) (<= 64 o2 127))))))

(defn safe-public-url?
  "True only when `url` is an http(s) URI pointing to a non-private, non-local host."
  [url]
  (try
    (let [u (URI. (str url))
          scheme (some-> (.getScheme u) str/lower-case)
          host (some-> (.getHost u) str/lower-case)]
      (boolean
       (and (#{"http" "https"} scheme)
            (string? host)
            (not (str/blank? host))
            (str/includes? host ".")
            (not= host "localhost")
            (not (str/ends-with? host ".local"))
            (not (str/ends-with? host ".internal"))
            (not (str/ends-with? host ".localhost"))
            (not (str/includes? host ":"))
            (not (private-ipv4? host)))))
    (catch Exception _e false)))

(defn github-repo-coords
  "When `url` is `https://github.com/<owner>/<repo>`, return `[owner repo]`, else nil."
  [url]
  (when-let [[_ owner repo]
             (re-matches #"https?://(?:www\.)?github\.com/([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+?)(?:\.git)?(?:/|$|\?|#).*"
                         (str url))]
    (when-not (#{"settings" "orgs" "topics" "explore" "marketplace" "notifications" "issues" "pulls"}
               (str/lower-case owner))
      [owner repo])))

(defn- clip [s]
  (let [t (-> (str (or s "")) (str/replace #"\s+" " ") str/trim)]
    (when-not (str/blank? t)
      (if (> (count t) max-field-chars)
        (str (subs t 0 (dec max-field-chars)) "…")
        t))))

(defn- parse-html-meta [html]
  (let [chunk (if (> (count html) max-html-chars) (subs html 0 max-html-chars) html)
        title (some-> (second (re-find #"(?is)<title[^>]*>(.*?)</title>" chunk)) clip)
        desc (some-> (or (second (re-find #"(?is)<meta[^>]+name=[\"']description[\"'][^>]+content=[\"']([^\"']+)[\"']" chunk))
                         (second (re-find #"(?is)<meta[^>]+content=[\"']([^\"']+)[\"'][^>]+name=[\"']description[\"']" chunk)))
                     clip)]
    (cond-> {}
      title (assoc :title title)
      desc (assoc :description desc))))

(defn- default-http-fetch [url timeout-ms]
  (let [gh (github-repo-coords url)]
    (if gh
      (let [[owner repo] gh
            resp (http/get (str "https://api.github.com/repos/" owner "/" repo)
                           {:timeout timeout-ms
                            :throw false
                            :headers {"Accept" "application/vnd.github+json"
                                      "User-Agent" "theseus-link-preview"}})]
        (when (= 200 (:status resp))
          (let [d (json/parse-string (str (:body resp)) true)]
            {:kind :github
             :url url
             :title (clip (:full_name d))
             :description (clip (:description d))
             :stars (:stargazers_count d)
             :language (:language d)})))
      (let [resp (http/get url {:timeout timeout-ms
                                :throw false
                                :headers {"User-Agent" "theseus-link-preview"}})]
        (when (= 200 (:status resp))
          (let [m (parse-html-meta (str (:body resp)))]
            (when (seq m)
              (assoc m :kind :web :url url))))))))

(defn fetch-preview
  "Fetch bounded metadata for a single `url` (returning nil if unsafe or unreachable)."
  ([url] (fetch-preview url {}))
  ([url {:keys [timeout-ms fetcher] :or {timeout-ms default-timeout-ms}}]
   (when (safe-public-url? url)
     (let [res (try
                 ((or fetcher default-http-fetch) url (long timeout-ms))
                 (catch Exception _e ::fetch-error))]
       (when (map? res) res)))))

(defn- format-item [{:keys [url title description stars language]}]
  (str "- " url
       (when title (str " — " title))
       (when (or stars language)
         (str " (" (str/join ", " (remove nil? [(when stars (str stars "★")) language])) ")"))
       (when description (str ": " description))))

(defn prefetch-block
  "Extract public URLs from `prompt`, fetch bounded metadata, and return a
   data-taint-enveloped Markdown block (or nil when no safe URLs yield metadata)."
  ([prompt] (prefetch-block prompt {}))
  ([prompt opts]
   (let [urls (filterv safe-public-url? (extract-urls prompt))]
     (when (seq urls)
       (let [items (vec (keep #(fetch-preview % opts) urls))]
         (when (seq items)
           (let [raw (str "## Prefetched Link Metadata\n" (str/join "\n" (map format-item items)))]
             (:text (sec/sanitize-untrusted-text raw {:tool "link_preview" :wrap? true})))))))))
