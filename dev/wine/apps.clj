(require 'clojure.java.shell)
(require '[ableger.gvisor :as m] '[clojure.string :as str] '[clojure.java.io :as io])
(def rt (m/open-runtime {:runsc "/gvisor/runsc" :store "/tmp/m" :incremental? (some? (System/getenv "INCREMENTAL")) :flags ["--ignore-cgroups"]}))
(def env {"PATH" "/opt/wine-stable/bin:/usr/bin:/bin" "WINEARCH" "wow64" "HOME" "/w" "DISPLAY" ":1" "WINEPREFIX" "/w/p" "WINEDEBUG" "-all"})
(defn sh [label x c] (let [t (System/nanoTime) r (m/step rt x {:seed :same :ms 60000 :limit 20000000 :env env :command ["bash" "-c" c]})]
                       (println label (quot (- (System/nanoTime) t) 1000000) "ms exit" (:exit r) (let [o (str/trim (:out r))] (subs o 0 (min 300 (count o)))) (let [e (:err r)] (subs e 0 (min 400 (count e))))) r))
(def title "xdotool search --name 'Invoices [0-9]' getwindowname | tail -1")
(defn shot [n x] (let [r (sh (str "shot " n) x "import -window root png:- | base64 -w0 > /tmp/b; wc -c < /tmp/b >&2; cat /tmp/b")]
                   (with-open [o (io/output-stream (str "/shots/" n ".png"))] (.write o (.decode (java.util.Base64/getDecoder) (str/trim (:out r)))))))
(try
  (let [t (System/nanoTime)
        root (m/boot! rt {:rootfs "/root-wine" :uid 1000 :gid 1000 :env env :cwd "/w" :command ["bash" "/start.sh"]
                          :ready ["test" "-e" "/tmp/ready"] :ms 150000})
        _ (println "boot" (quot (- (System/nanoTime) t) 1000000) "ms")
        add (fn [x l i p] (:machine (sh l x (str title "; xdotool search --name 'Invoices [0-9]' windowactivate mousemove --window %1 100 53 click 1; sleep 0.3; xdotool type --delay 20 '" i "'; xdotool key Tab; xdotool type --delay 20 '" p "'; xdotool key Return; sleep 0.7; tr -d '\n' < /w/p/drive_c/invoice.xml; echo; " title))))
        _ (sh "started" root "cat /tmp/started; ps ax | grep -ci '[.]exe'")
        a (add root "common" "Coffee machine" "450.00")
        b (add a "left" "Milk" "1.20")
        c (add a "right" "Repair" "80.00")
        cc (add c "right2" "Travel" "35.50")]
    (shot "wleft" b) (shot "wright" cc)
    (println (:out (clojure.java.shell/sh "du" "-sh" "/tmp/m"))))
  (catch Throwable e (println "FAILED" (ex-message e) (str/join (take 1500 (pr-str (ex-data e)))))))
(m/close-runtime! rt) (shutdown-agents)
