(ns bb-agent.repl-flowbook
  "Interactive Flowbook Notebooks (HTML + GFM Markdown) and `.edn.gz` I/O
   for `bb-agent.repl-trace` (v2.31.0, ADR 0232).

   Inspired by `flow-storm/flow-storm-flowbook-plugin`:
   - Self-contained offline `.html` Flowbooks with clickable `goto(idx)` chapter
     bookmarks, call-tree filtering, value inspector, hotspot stats, and live
     frame-to-frame diffing (zero CDN, zero external scripts, XSS-escaped).
   - Portable `.md` Flowbooks for PRs, ADRs, Telegram, and post-mortems.
   - Mandatory `session/redact-secrets` before any bytes touch disk."
  (:require [babashka.fs :as fs]
            [bb-agent.session :as session]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream]
           [java.util.zip GZIPInputStream GZIPOutputStream]))

(defn gzip-str ^bytes [^String s]
  (let [baos (ByteArrayOutputStream.)]
    (with-open [gz (GZIPOutputStream. baos)]
      (.write gz (.getBytes s "UTF-8")))
    (.toByteArray baos)))

(defn gunzip-str ^String [^bytes bs]
  (with-open [gz (GZIPInputStream. (ByteArrayInputStream. bs))]
    (slurp gz :encoding "UTF-8")))

(defn- chmod-600! [path]
  (when-not (str/includes? (str/lower-case (System/getProperty "os.name" "")) "win")
    (fs/set-posix-file-permissions path "rw-------")))

(defn read-archive
  "Read and validate a `.edn.gz` Flowbook archive from `file-path`."
  [file-path]
  (cond
    (or (not (string? file-path)) (str/blank? file-path))
    {:ok? false :error "Flowbook path is required"}

    (not (fs/regular-file? file-path))
    {:ok? false :error (str "Flowbook file not found: " file-path)}

    :else
    (let [raw (try (edn/read-string (gunzip-str (fs/read-all-bytes file-path)))
                   (catch Exception e {:parse-error (ex-message e)}))]
      (cond
        (:parse-error raw) {:ok? false :error (str "Invalid flowbook archive: " (:parse-error raw))}
        (or (not= :theseus-flowbook/v1 (:format raw)) (not (vector? (:frames raw))))
        {:ok? false :error "Unrecognized flowbook format"}
        :else {:ok? true :flowbook raw}))))

(defn write-archive!
  "Write secret-redacted `frames` to a `0600` `.edn.gz` Flowbook archive."
  [file-path frames {:keys [title notes]}]
  (let [payload (cond-> {:format :theseus-flowbook/v1
                         :saved-at (str (java.time.Instant/now))
                         :frame-count (count frames)
                         :frames (vec frames)}
                  (and (string? title) (not (str/blank? title))) (assoc :title title)
                  (seq notes) (assoc :notes (vec notes)))
        redacted (session/redact-secrets (pr-str payload))
        bs (gzip-str redacted)
        dest (fs/path file-path)]
    (when-let [par (fs/parent dest)] (fs/create-dirs par))
    (fs/write-bytes dest bs)
    (chmod-600! dest)
    {:ok? true :file (str dest) :frame-count (count frames) :bytes (alength bs)}))

(defn compute-stats
  "Pure: aggregate per-function hotspot statistics from `frames`."
  [frames]
  (let [rnd (fn [x] (/ (double (Math/round (* (double x) 1000.0))) 1000.0))]
    (->> (group-by :fn frames)
         (map (fn [[f xs]]
                (let [ms (vec (sort (map #(double (or (:ms %) 0.0)) xs)))
                      n (count ms)
                      tot (reduce + 0.0 ms)]
                  {:fn (str (or f "<unknown>"))
                   :calls n
                   :errors (count (filter :error xs))
                   :total-ms (rnd tot)
                   :mean-ms (rnd (/ tot (double n)))
                   :p95-ms (rnd (nth ms (min (dec n) (long (Math/floor (* 0.95 (dec n)))))))
                   :max-ms (rnd (peek ms))})))
         (sort-by (comp - :total-ms))
         vec)))

(defn- clip [x n]
  (let [s (if (string? x) x (pr-str x))]
    (if (> (count s) n) (str (subs s 0 n) "...") s)))

(defn- html-escape [s]
  (-> (str (or s ""))
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")
      (str/replace "\"" "&quot;")
      (str/replace "'" "&#39;")))

(defn- safe-json-script [data]
  (-> (json/generate-string data)
      (str/replace "</" "<\\/")
      (str/replace "<!--" "<\\!--")))

(defn- mermaid-id [idx] (str "N" idx))

(defn build-call-graph
  "Pure: derive a weighted directed execution call-flow graph (`:nodes`, `:edges`,
   and `:mermaid` flowchart LR) from recorded timeline `frames` (ADR 0233)."
  [frames]
  (let [fs* (vec frames)
        by-idx (into {} (map (juxt :idx identity) fs*))
        rnd (fn [x] (/ (double (Math/round (* (double x) 1000.0))) 1000.0))
        nodes (->> (group-by :fn fs*)
                   (map (fn [[f xs]]
                          {:fn (str (or f "<unknown>"))
                           :calls (count xs)
                           :errors (count (filter :error xs))
                           :total-ms (rnd (reduce + 0.0 (map #(double (or (:ms %) 0.0)) xs)))
                           :threads (vec (sort (distinct (keep :thread xs))))}))
                   (sort-by (comp - :total-ms)) vec)
        id-map (into {} (map-indexed (fn [i n] [(:fn n) (mermaid-id i)]) nodes))
        edges (->> fs*
                   (keep (fn [f]
                           (when-let [p (some-> (:parent-idx f) by-idx)]
                             {:from (str (or (:fn p) "<unknown>"))
                              :to (str (or (:fn f) "<unknown>"))
                              :ms (double (or (:ms f) 0.0))
                              :err? (boolean (:error f))})))
                   (group-by (juxt :from :to))
                   (map (fn [[[from to] xs]]
                          {:from from :to to :calls (count xs)
                           :errors (count (filter :err? xs))
                           :total-ms (rnd (reduce + 0.0 (map :ms xs)))}))
                   (sort-by (comp - :calls)) vec)
        m-lines (concat
                 ["flowchart LR"]
                 (for [{:keys [fn calls errors total-ms]} nodes]
                   (let [nid (get id-map fn)
                         lbl (str fn " (" calls "x, " total-ms "ms" (when (pos? errors) (str ", " errors " err")) ")")]
                     (str "  " nid "[\"" (str/replace lbl "\"" "'") "\"]"
                          (when (pos? errors) (str "\n  style " nid " fill:#3d1616,stroke:#f85149")))))
                 (for [{:keys [from to calls total-ms]} edges]
                   (str "  " (get id-map from) " -->|\"" calls "x / " total-ms "ms\"| " (get id-map to))))]
    {:node-count (count nodes) :edge-count (count edges)
     :nodes nodes :edges edges :mermaid (str/join "\n" m-lines)}))

(defn- classify-io-frame [f]
  (let [fn-l (str/lower-case (str (or (:fn f) "")))
        a0 (first (:args f))
        ret (:ret f)]
    (cond
      (or (str/includes? fn-l "http") (str/includes? fn-l "provider/chat") (str/includes? fn-l "telegram/api"))
      (let [url (or (when (string? a0) a0) (when (map? a0) (or (:uri a0) (:url a0))))
            method (or (when (map? a0) (:method a0)) (last (str/split fn-l #"/")))]
        {:kind :http :method (str/upper-case (name (or method "req")))
         :url (session/redact-secrets (clip (or url "") 200))
         :status (when (map? ret) (:status ret))})

      (or (str/includes? fn-l "sqlite") (str/includes? fn-l "datalog/q") (str/includes? fn-l "jdbc"))
      (let [q (first (filter #(or (string? %) (vector? %)) (:args f)))]
        {:kind :sql :query (session/redact-secrets (clip (or q "") 240))})

      (or (str/includes? fn-l "handle-tool-request") (str/includes? fn-l "tool/run") (str/includes? fn-l "tool."))
      (let [tname (or (when (map? a0) (or (:tool/name a0) (:name a0))) (:fn f))]
        {:kind :tool :tool (str tname)
         :status (when (map? ret) (:status ret))})

      :else nil)))

(defn extract-io-lens
  "Pure: extract domain I/O events (`:http`, `:sql`, `:tool`) from recorded `frames`
   with parent-request causal attribution and mandatory secret redaction (ADR 0233)."
  [frames {:keys [kind]}]
  (let [fs* (vec frames)
        by-idx (into {} (map (juxt :idx identity) fs*))
        k-filt (when (and kind (not= "auto" (str/lower-case (name kind))))
                 (keyword (str/lower-case (name kind))))
        root-of (fn [f]
                  (loop [cur f seen #{}]
                    (let [p (some-> (:parent-idx cur) by-idx)]
                      (if (or (nil? p) (contains? seen (:idx p)))
                        cur
                        (recur p (conj seen (:idx cur)))))))
        events (->> fs*
                    (keep (fn [f]
                            (when-let [io (classify-io-frame f)]
                              (when (or (nil? k-filt) (= k-filt (:kind io)))
                                (let [rt (root-of f)
                                      par (some-> (:parent-idx f) by-idx)]
                                  (cond-> (merge io {:idx (:idx f) :fn (:fn f) :ms (:ms f)
                                                     :thread (:thread f) :root-idx (:idx rt) :root-fn (:fn rt)})
                                    par (assoc :parent-idx (:idx par) :parent-fn (:fn par))
                                    (:error f) (assoc :error (session/redact-secrets (clip (:error f) 180)))))))))
                    vec)]
    {:kind (or k-filt :auto)
     :total-frames (count fs*)
     :event-count (count events)
     :counts (frequencies (map :kind events))
     :events events}))

(defn render-markdown
  "Render a secret-redacted GFM Markdown Flowbook from `{:title :notes :frames}`."
  [{:keys [title notes frames]}]
  (let [t (or (not-empty (str/trim (str (or title "")))) "Theseus Flowbook")
        fs* (vec frames)
        stats (compute-stats fs*)
        by-idx (into {} (map (juxt :idx identity) fs*))
        sb (StringBuilder.)]
    (.append sb (str "# " t "\n\n"))
    (.append sb (str "- **Frames:** " (count fs*)
                     " | **Functions:** " (count stats)
                     " | **Errors:** " (count (filter :error fs*))
                     " | **Threads:** " (count (distinct (keep :thread fs*))) "\n\n"))
    (when (seq notes)
      (.append sb "## Chapters & Bookmarks\n\n")
      (doseq [{:keys [idx title note]} notes]
        (let [f (get by-idx idx)]
          (.append sb (str "### [#" idx "] " (or title (:fn f) "Frame") "\n"))
          (when note (.append sb (str note "\n\n")))
          (when f
            (.append sb (str "- **Fn:** `" (:fn f) "` (`" (:ms f) " ms`, thread `" (or (:thread f) "?") "`)\n"
                             "- **Args:** `" (clip (:args f) 240) "`\n"
                             (if (:error f)
                               (str "- **Error:** `" (clip (:error f) 240) "`\n\n")
                               (str "- **Ret:** `" (clip (:ret f) 240) "`\n\n"))))))))
    (when (seq stats)
      (.append sb "## Hotspot Stats\n\n| Function | Calls | Errors | Total ms | Mean ms | p95 ms | Max ms |\n|---|---:|---:|---:|---:|---:|---:|\n")
      (doseq [{:keys [fn calls errors total-ms mean-ms p95-ms max-ms]} stats]
        (.append sb (str "| `" fn "` | " calls " | " errors " | " total-ms " | " mean-ms " | " p95-ms " | " max-ms " |\n")))
      (.append sb "\n"))
    (let [g (build-call-graph fs*)]
      (when (pos? (:edge-count g))
        (.append sb (str "## Call Flow Graph\n\n```mermaid\n" (:mermaid g) "\n```\n\n"))))
    (.append sb "## Execution Timeline\n\n")
    (doseq [f fs*]
      (let [indent (apply str (repeat (min 12 (long (or (:depth f) 0))) "  "))]
        (.append sb (str indent "- **#" (:idx f) "** `" (:fn f) "` (" (:ms f) " ms"
                         (when (:thread f) (str ", " (:thread f))) ")"
                         (if (:error f)
                           (str " **ERROR:** `" (clip (:error f) 140) "`")
                           (str " → `" (clip (:ret f) 140) "`"))
                         "\n"))))
    (session/redact-secrets (str sb))))

(def ^:private html-template
  "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">
<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">
<title>__TITLE__</title>
<style>
:root{--bg:#0d1117;--panel:#161b22;--bd:#30363d;--fg:#e6edf3;--muted:#8b949e;--acc:#58a6ff;--err:#f85149;--ok:#3fb950}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--fg);font:14px/1.5 ui-monospace,SFMono-Regular,Menlo,monospace}
header{padding:14px 20px;border-bottom:1px solid var(--bd);display:flex;justify-content:space-between;align-items:center;gap:12px;flex-wrap:wrap}
h1{margin:0;font-size:16px}.meta{color:var(--muted);font-size:12px}
main{display:grid;grid-template-columns:1.1fr 1fr;gap:14px;padding:14px 20px;max-width:1600px;margin:0 auto}
@media(max-width:960px){main{grid-template-columns:1fr}}
.card{background:var(--panel);border:1px solid var(--bd);border-radius:8px;padding:12px;overflow:auto}
.card h2{margin:0 0 8px;font-size:13px;color:var(--acc);text-transform:uppercase;letter-spacing:.04em}
.chapters{display:flex;flex-wrap:wrap;gap:8px;margin-bottom:10px}
.chap{background:#1f2937;border:1px solid var(--bd);color:var(--fg);padding:6px 10px;border-radius:6px;cursor:pointer;text-align:left}
.chap:hover{border-color:var(--acc)}.chap small{display:block;color:var(--muted);font-size:11px}
.controls{display:flex;gap:8px;margin-bottom:8px;flex-wrap:wrap}
input,select,button{background:var(--bg);color:var(--fg);border:1px solid var(--bd);border-radius:5px;padding:5px 8px;font:inherit}
button{cursor:pointer}button:hover{border-color:var(--acc)}
.frame{padding:5px 8px;border-radius:4px;cursor:pointer;border-left:2px solid transparent;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.frame:hover{background:#1f2937}.frame.sel{background:#1c2d42;border-left-color:var(--acc)}.frame.err{color:var(--err)}
.badge{color:var(--muted);font-size:11px;margin-left:6px}
pre{background:var(--bg);border:1px solid var(--bd);border-radius:6px;padding:10px;white-space:pre-wrap;word-break:break-word;max-height:280px;overflow:auto;margin:6px 0}
table{width:100%;border-collapse:collapse;font-size:12px}th,td{padding:4px 6px;border-bottom:1px solid var(--bd);text-align:left}
.diff-a{color:var(--err)}.diff-b{color:var(--ok)}
</style></head><body>
<header><h1>__TITLE__</h1><div class=\"meta\" id=\"meta\"></div></header>
<main>
  <section class=\"card\">
    <div id=\"chap-wrap\" style=\"display:none\"><h2>Chapters (Click to Time-Travel)</h2><div class=\"chapters\" id=\"chapters\"></div></div>
    <h2>Execution Timeline</h2>
    <div class=\"controls\">
      <input id=\"q\" placeholder=\"Filter fn, thread, or value...\" style=\"flex:1\">
      <label><input type=\"checkbox\" id=\"onlyErr\"> Errors only</label>
    </div>
    <div id=\"tl\" style=\"max-height:540px;overflow:auto\"></div>
  </section>
  <section style=\"display:flex;flex-direction:column;gap:14px\">
    <div class=\"card\"><h2>Frame Inspector</h2><div id=\"insp\">Click any frame or chapter to inspect.</div></div>
    <div class=\"card\"><h2>Time-Travel Diff</h2>
      <div class=\"controls\">
        <select id=\"fromIdx\"></select><span>&harr;</span><select id=\"toIdx\"></select>
        <button id=\"diffBtn\">Diff</button>
      </div>
      <div id=\"diffOut\" class=\"meta\">Select two frames to compare.</div>
    </div>
    <div class=\"card\"><h2>Hotspot Stats</h2><div id=\"stats\"></div></div>
  </section>
</main>
<script>
const FB=__DATA__;
const esc=s=>String(s??'').replace(/[&<>\"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','\"':'&quot;',\"'\":'&#39;'}[c]));
const byIdx=new Map(FB.frames.map(f=>[f.idx,f]));
let selIdx=FB.frames.length?FB.frames[0].idx:null;
document.getElementById('meta').textContent=`${FB.frames.length} frames | ${FB.stats.length} fns | ${FB.frames.filter(f=>f.error).length} errors`;
function renderChapters(){
  if(!FB.notes||!FB.notes.length)return;
  document.getElementById('chap-wrap').style.display='block';
  document.getElementById('chapters').innerHTML=FB.notes.map(n=>`<button class=\"chap\" onclick=\"gotoLocation(${n.idx})\"><b>#${esc(n.idx)} ${esc(n.title||'Chapter')}</b><small>${esc(n.note||'')}</small></button>`).join('');
}
function renderStats(){
  document.getElementById('stats').innerHTML='<table><tr><th>Fn</th><th>Calls</th><th>Err</th><th>Total ms</th><th>Max ms</th></tr>'+
    FB.stats.map(s=>`<tr><td>${esc(s.fn)}</td><td>${s.calls}</td><td>${s.errors}</td><td>${s['total-ms']}</td><td>${s['max-ms']}</td></tr>`).join('')+'</table>';
}
function renderTimeline(){
  const q=document.getElementById('q').value.toLowerCase();
  const oe=document.getElementById('onlyErr').checked;
  const rows=FB.frames.filter(f=>(!oe||f.error)&&(!q||JSON.stringify(f).toLowerCase().includes(q)));
  document.getElementById('tl').innerHTML=rows.map(f=>{
    const pad=(Math.min(10,f.depth||0)*14);
    const cls='frame'+(f.idx===selIdx?' sel':'')+(f.error?' err':'');
    return `<div class=\"${cls}\" id=\"f-${f.idx}\" style=\"padding-left:${pad+8}px\" onclick=\"gotoLocation(${f.idx})\"><b>#${f.idx}</b> ${esc(f.fn)}<span class=\"badge\">${f.ms}ms [${esc(f.thread||'')}]</span></div>`;
  }).join('');
}
function stackFor(idx){const out=[];let cur=byIdx.get(idx),seen=new Set();while(cur&&!seen.has(cur.idx)&&out.length<64){out.push(cur);seen.add(cur.idx);cur=cur['parent-idx']!=null?byIdx.get(cur['parent-idx']):null;}return out.reverse();}
window.gotoLocation=function(idx){
  selIdx=idx;renderTimeline();
  const el=document.getElementById('f-'+idx);if(el)el.scrollIntoView({block:'nearest'});
  const f=byIdx.get(idx);if(!f)return;
  const stk=stackFor(idx).map(x=>`<a href=\"#\" style=\"color:var(--acc)\" onclick=\"gotoLocation(${x.idx});return false\">#${x.idx} ${esc(x.fn)}</a>`).join(' &rarr; ');
  document.getElementById('insp').innerHTML=`<div><b>#${f.idx} ${esc(f.fn)}</b> <span class=\"badge\">${f.ms}ms | thread: ${esc(f.thread||'')}</span></div>`+
    `<div class=\"meta\" style=\"margin:6px 0\">Stack: ${stk}</div>`+
    `<div><b>Args</b><pre>${esc(f.args)}</pre></div>`+
    (f.error?`<div class=\"diff-a\"><b>Error</b><pre>${esc(f.error)}</pre></div>`:`<div><b>Return</b><pre>${esc(f.ret)}</pre></div>`);
};
function runDiff(){
  const a=byIdx.get(Number(document.getElementById('fromIdx').value));
  const b=byIdx.get(Number(document.getElementById('toIdx').value));
  if(!a||!b)return;
  const va=a.error||a.ret||'',vb=b.error||b.ret||'';
  document.getElementById('diffOut').innerHTML=va===vb?'<span class=\"diff-b\">Identical values.</span>':
    `<div class=\"diff-a\"><b>Before (#${a.idx} ${esc(a.fn)})</b><pre>${esc(va)}</pre></div><div class=\"diff-b\"><b>After (#${b.idx} ${esc(b.fn)})</b><pre>${esc(vb)}</pre></div>`;
}
const opts=FB.frames.map(f=>`<option value=\"${f.idx}\">#${f.idx} ${esc(f.fn)}</option>`).join('');
document.getElementById('fromIdx').innerHTML=opts;document.getElementById('toIdx').innerHTML=opts;
if(FB.frames.length>1)document.getElementById('toIdx').value=FB.frames[FB.frames.length-1].idx;
document.getElementById('q').oninput=renderTimeline;document.getElementById('onlyErr').onchange=renderTimeline;
document.getElementById('diffBtn').onclick=runDiff;
renderChapters();renderStats();renderTimeline();if(selIdx!=null)gotoLocation(selIdx);
</script></body></html>")

(defn render-html
  "Render a standalone, offline, XSS-safe, secret-redacted interactive HTML Flowbook."
  [{:keys [title notes frames]}]
  (let [t (or (not-empty (str/trim (str (or title "")))) "Theseus Flowbook")
        fs* (mapv (fn [f]
                    {:idx (:idx f) :parent-idx (:parent-idx f) :depth (:depth f)
                     :thread (:thread f) :fn (:fn f) :ms (:ms f)
                     :args (session/redact-secrets (clip (:args f) 2000))
                     :ret (when-not (:error f) (session/redact-secrets (clip (:ret f) 2000)))
                     :error (when (:error f) (session/redact-secrets (clip (:error f) 2000)))})
                  frames)
        notes* (mapv (fn [n]
                       {:idx (:idx n)
                        :title (session/redact-secrets (str (or (:title n) "")))
                        :note (session/redact-secrets (str (or (:note n) "")))})
                     (or notes []))
        payload {:title (session/redact-secrets t)
                 :notes notes*
                 :stats (compute-stats frames)
                 :frames fs*}
        escaped-title (html-escape (session/redact-secrets t))]
    (-> html-template
        (str/replace "__TITLE__" escaped-title)
        (str/replace "__DATA__" (safe-json-script payload)))))

(defn export-flowbook!
  "Write an interactive `.html` or `.md` Flowbook to `file-path` (`0600` perms)."
  [file-path {:keys [format] :as fb}]
  (let [p (str file-path)
        fmt (or (some-> format name str/lower-case keyword)
                (if (str/ends-with? (str/lower-case p) ".md") :md :html))
        body (if (= fmt :md) (render-markdown fb) (render-html fb))
        dest (fs/path p)]
    (when-let [par (fs/parent dest)] (fs/create-dirs par))
    (spit (str dest) body)
    (chmod-600! dest)
    {:ok? true :file (str dest) :format fmt :frame-count (count (:frames fb)) :bytes (count (.getBytes body "UTF-8"))}))

(defn -main [& args]
  (let [[in-file & rest-args] args]
    (if (or (nil? in-file) (= "-h" in-file) (= "--help" in-file))
      (do (println "Usage: bb flowbook <trace.edn.gz> [--out <out.html|out.md>] [--title \"...\"]")
          (System/exit (if in-file 0 1)))
      (let [opts (loop [xs rest-args acc {}]
                   (if (empty? xs) acc
                       (case (first xs)
                         "--out" (recur (nnext xs) (assoc acc :out (second xs)))
                         "--title" (recur (nnext xs) (assoc acc :title (second xs)))
                         (recur (next xs) acc))))
            loaded (read-archive in-file)]
        (if-not (:ok? loaded)
          (do (binding [*out* *err*] (println (:error loaded)))
              (System/exit 1))
          (let [fb (cond-> (:flowbook loaded) (:title opts) (assoc :title (:title opts)))
                out (or (:out opts) (str (str/replace in-file #"\.edn\.gz$" "") ".html"))
                res (export-flowbook! out fb)]
            (println (str "Flowbook exported (" (name (:format res)) ", " (:frame-count res) " frames, " (:bytes res) " bytes) -> " (:file res)))))))))
