(ns ableger.archive-test
  "Machines that move to another server through a konserve store. See dev/test.sh. ARCHIVE is the
   configuration of the store, a directory by itself."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [ableger.archive :as archive]
            [ableger.gvisor :as m]
            [ableger.gvisor-test :refer [failure here out say]]
            [konserve.core :as k])
  (:import [java.nio.file Files] [java.nio.file.attribute FileAttribute]))

(defn directory [] (str (Files/createTempDirectory "archive" (make-array FileAttribute 0))))

(defn store []
  (let [config (or (some-> (System/getenv "ARCHIVE") edn/read-string)
                   {:backend :file :path (str (directory) "/store") :id #uuid "6b0c5a0e-3a52-4f54-9f0e-0f4a7a5f1c11"})]
    (when (= :s3 (:backend config)) ((requiring-resolve 'clojure.core/require) 'konserve-s3.core))
    ((if (k/store-exists? config {:sync? true}) k/connect-store k/create-store) config {:sync? true})))

(deftest a-machine-goes-on-elsewhere
  (let [rt-in #(m/open-runtime {:runsc (System/getenv "RUNSC") :store % :incremental? (some? (System/getenv "INCREMENTAL"))
                                :flags ["--ignore-cgroups"]})
        go (fn [rt machine & words] (m/step rt machine {:seed :same :command (apply say words)}))
        here-store (directory) rt (rt-in here-store) st (store) ar (archive/open st) other (rt-in (directory)) ar2 (archive/open st)
        pieces #(:pieces (archive/counts ar))]
    (try
      (let [root (m/boot! rt {:rootfs "/" :command ["python3" "/t/guest.py"] :mounts {here "/t"} :env {"MB" 32}
                              :ready (say "total") :reseed (say "seed" "$SEED")})
            a (:machine (go rt root "add" 1))]
        (is (nil? (archive/put! ar rt "a")) "nothing is saved")
        (m/save! rt "a" a {:of "a"})
        (is (archive/put! ar rt "a"))
        (let [before (pieces) b (:machine (go rt a "add" 10))]
          (is (pos? before))
          (m/save! rt "b" b {:of "b"})
          (archive/put! ar rt "b")
          (println "archive:" (archive/counts ar))
          (when (:incremental? rt) (is (< (- (pieces) before) 10) "what a and b share is there already"))
          (let [n (pieces)] (archive/put! ar rt "b") (is (= n (pieces)))))
        (is (nil? (m/load! other "a")))
        (doseq [[name total] {"a" "1" "b" "11"}]
          (is (archive/fetch! ar2 other name))
          (let [{:keys [machine data]} (m/load! other name)]
            (is (= {:of name} data))
            (is (= total (out (go other machine "total"))))))
        (when (:incremental? rt)
          (is (< (:fetched (archive/counts ar2)) (* 1.5 (pieces))) "what they share is fetched once"))
        (testing "what no name needs is removed, the rest stays"
          (is (= #{"a" "b"} (archive/names ar)))
          (is (zero? (archive/collect! ar)))
          (archive/forget! ar "a")
          (archive/collect! ar)
          (m/forget! other "b")
          (archive/fetch! (archive/open st) other "b")
          (is (= "11" (out (go other (:machine (m/load! other "b")) "total"))))
          (archive/forget! ar "b")
          (is (pos? (archive/collect! ar)))
          (is (empty? (k/keys st {:sync? true})))
          (is (nil? (archive/fetch! ar other "b")))))
      (testing "damage is noticed"
        (let [root (m/boot! rt {:rootfs "/" :command ["sleep" "1000"]})]
          (m/save! rt "c" root nil) (archive/put! ar rt "c")
          (let [[_ d] (first (filter #(= :piece (first %)) (map :key (k/keys st {:sync? true}))))]
            (k/dissoc st [:piece d] {:sync? true})
            (is (= ::archive/damaged (failure #(archive/fetch! ar2 other "c"))))
            (is (nil? (m/saved other "c"))))))
      (finally (run! archive/close! [ar ar2]) (run! m/close-runtime! [rt other])))))
