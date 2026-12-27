(require 'clojure.java.shell)
(require '[ableger.gvisor :as m] '[clojure.string :as str] '[clojure.java.io :as io])
(def rt (m/open-runtime {:runsc "/gvisor/runsc" :store "/tmp/m" :incremental? true :flags ["--ignore-cgroups"]}))
(def page "<title>shop</title><body style='font:28px sans-serif;margin:40px'><h2>Order form</h2><input id=i autofocus style='font-size:28px'> <button id=b style='font-size:28px' onclick='items.push(i.value);i.value=\"\";i.focus();draw()'>Add</button><ul id=l></ul><p id=t></p><script>let items=[],n=0;function draw(){l.innerHTML=items.map(x=>`<li>${x}`).join(``)};setInterval(()=>{t.textContent=`page alive for `+(++n)+` ticks`;document.title=`n`+n+` items `+items.join(`,`)},200)</script>")
(def start (str "cat > /w/p.html <<'X'\n" page "\nX\nXvfb :1 -screen 0 1000x700x24 >/dev/null 2>&1 & sleep 2; export DISPLAY=:1; openbox >/dev/null 2>&1 & sleep 1; chromium --no-sandbox --disable-gpu --disable-dev-shm-usage --no-first-run --user-data-dir=/w/prof --window-size=1000,700 --window-position=0,0 file:///w/p.html >/w/log 2>&1"))
(def env {"HOME" "/w" "DISPLAY" ":1"})
(defn sh [label x c] (let [t (System/nanoTime) r (m/step rt x {:seed :same :ms 60000 :limit 20000000 :env env :command ["bash" "-c" c]})]
                       (println label (quot (- (System/nanoTime) t) 1000000) "ms exit" (:exit r) (let [o (str/trim (:out r))] (subs o 0 (min 300 (count o)))) (let [e (:err r)] (subs e 0 (min 400 (count e))))) r))
(def title "xdotool search --name 'items' getwindowname | tail -1")
(defn shot [n x] (let [r (sh (str "shot " n) x "import -window root png:- | base64 -w0 > /tmp/b; wc -c < /tmp/b >&2; cat /tmp/b")]
                   (with-open [o (io/output-stream (str "/shots/" n ".png"))] (.write o (.decode (java.util.Base64/getDecoder) (str/trim (:out r)))))))
(try
  (let [t (System/nanoTime)
        root (m/boot! rt {:rootfs "/root-web" :uid 1000 :gid 1000 :env env :cwd "/w" :command ["bash" "-c" start]
                          :ready ["bash" "-c" "xdotool search --name 'items' >/dev/null 2>&1"] :ms 90000})
        _ (println "boot" (quot (- (System/nanoTime) t) 1000000) "ms")
        add (fn [x l w] (:machine (sh l x (str title "; xdotool mousemove 150 287 click 1; sleep 0.3; xdotool type --delay 20 '" w "'; sleep 0.2; xdotool mousemove 445 287 click 1; sleep 0.5; " title))))
        _ (shot "root" root)
        a (add root "common" "coffee")
        b (add a "left" "milk")
        c (add a "right" "sugar")
        cc (add c "right2" "spoon")]
    (shot "left" b) (shot "right" cc)
    (sh "mem" cc "ls /proc | grep -c '^[0-9]'; grep -E 'MemTotal|MemFree|^Cached' /proc/meminfo")
    (println (:out (clojure.java.shell/sh "du" "-sh" "/tmp/m"))))
  (catch Throwable e (println "FAILED" (ex-message e) (str/join (take 1500 (pr-str (ex-data e)))))))
(m/close-runtime! rt) (shutdown-agents)
