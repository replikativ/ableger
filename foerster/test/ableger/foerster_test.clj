(ns ableger.foerster-test
  "Inference on programs in machines against exact answers. The numbers of particles are
   small, so the tolerances are wide; the seeds are fixed."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [ableger.effects :as e]
            [ableger.foerster :as mf]
            [ableger.gvisor :as m]
            [org.replikativ.foerster.core :as infer :refer [sample observe]]
            [org.replikativ.foerster.dist :as dist]
            [org.replikativ.foerster.inference.scmc :as scmc]
            [org.replikativ.foerster.measure :as measure]
            [org.replikativ.spindel.core :as sp])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(def ^:dynamic *host* nil)
(use-fixtures :each
  (fn [f]
    (let [rt (m/open-runtime {:runsc (System/getenv "RUNSC") :flags ["--ignore-cgroups"]
                              :incremental? (some? (System/getenv "INCREMENTAL"))
                              :store (str (Files/createTempDirectory "machines" (into-array FileAttribute [])))})
          host (e/open-host rt {:max-live 100})]
      (try (binding [*host* host] (f)) (finally (try (e/close-host! host) (finally (m/close-runtime! rt))))))))

(def here (System/getProperty "user.dir"))
(def ^:dynamic *options* nil)
(defn program [& arguments]
  (e/start *host* (merge *options* {:rootfs "/" :command (into ["python3" "/test/walk.py"] arguments) :env {"PYTHONDONTWRITEBYTECODE" 1}
                                    :mounts {(str here "/resources/ableger/guest") "/guest" (str here "/foerster/test/ableger") "/test"}})))

(defn infer! [method model & args]
  (let [w (sp/world)]
    (try (let [r (sp/with-world w (sp/value (apply method model args) 600000 ::timeout))]
           (when (= ::timeout r) (throw (ex-info "timeout" {}))) r)
         (finally (sp/release-world! w)))))

(defn mean [r]
  (let [xs (map measure/get-value (measure/get-contexts r)) lw (vec (measure/get-log-weights r))
        mx (reduce max lw) ws (map #(Math/exp (- % mx)) lw)]
    (/ (reduce + (map * ws xs)) (reduce + ws))))

(defn exact-walk
  "[posterior mean of the last place, log evidence], by the Kalman filter."
  [ys]
  (reduce (fn [[m v l] y]
            (let [v (+ v 1.0) s (+ v 0.25) g (/ v s) d (- y m)]
              [(+ m (* g d)) (* v (- 1 g)) (- l (* 0.5 (+ (Math/log (* 2 Math/PI s)) (/ (* d d) s))))]))
          [0.0 0.0 0.0] ys))

(defn report [what t r]
  (println what "secs" (format "%.2f" (/ (- (System/nanoTime) t) 1e9)) "mean" (format "%.3f" (mean r)) (e/counts *host*)))

(defn walk-model
  "If the guest returns everything needed for the last observation, the last
   resampling step can fork just the value in Spindel."
  [finish?]
  (let [guest (mf/model (program (if finish? "finish" "walk")))]
    (if finish?
      (fn []
        (sp/task
         (let [[x y id] (sp/await (guest))]
           (observe (dist/normal x 0.5) y :id id)
           x)))
      guest)))

(deftest finishing-in-the-host
  (let [n 8
        run (fn [finish? threshold]
              (let [before (e/counts *host*)
                    r (infer! infer/smc-infer (walk-model finish?) n {:seed 1 :resample-threshold threshold})]
                {:cost (merge-with - (e/counts *host*) before)
                 :values (mapv measure/get-value (measure/get-contexts r))
                 :weights (vec (measure/get-log-weights r))
                 :evidence (measure/log-marginal r)}))]
    (doseq [threshold [0.0 ##Inf]]
      (let [guest (run false threshold) host (run true threshold)]
        (is (= (dissoc guest :cost) (dissoc host :cost)))
        (is (= n (- (:messages (:cost guest)) (:messages (:cost host)))))
        ;; The fixture has room for every particle. With this seed several
        ;; descendants of the final observation would have to resume Python.
        (when (= threshold ##Inf)
          (is (< (:copies (:cost host)) (:copies (:cost guest)))))))))

(deftest smc-on-a-walk
  (let [[m _ l] (exact-walk [0.8 1.9 2.7 4.1]) start (program "walk") t (System/nanoTime)
        r (infer! infer/smc-infer (mf/model start) 100 {:seed 1 :resample-threshold ##Inf})]
    (report "smc" t r)
    (is (< (abs (- m (mean r))) 0.25))
    (is (< (abs (- l (measure/log-marginal r))) 0.8))
    (is (= 100 (count (measure/get-contexts r))))))

(deftest nothing-is-frozen-between-barriers
  (let [start (program "walk") t (System/nanoTime)
        r (infer! infer/smc-infer (mf/model start) 20 {:seed 1 :resample-threshold 0.0})]
    (report "importance" t r)
    (testing "only the start is copied"
      (is (= 1 (:freezes (e/counts *host*))))
      (is (= 19 (:copies (e/counts *host*)))))))

(deftest a-seed-fixes-the-answer
  (let [start (program "walk") go #(let [r (infer! infer/smc-infer (mf/model start) 20 {:seed %})] [(mean r) (measure/log-marginal r)])]
    (is (= (go 7) (go 7)))
    (is (not= (go 7) (go 8)))))

(deftest a-program-of-random-length
  (let [n (range 0 60) w (map #(* (Math/pow 0.6 %) (Math/exp (* -0.5 (- % 3.0) (- % 3.0)))) n)
        exact (/ (reduce + (map * n w)) (reduce + w)) t (System/nanoTime)
        r (infer! infer/smc-infer (mf/model (program "depth")) 100 {:seed 3})]
    (report "depth" t r)
    (is (< (abs (- exact (mean r))) 0.4))))

;; Methods that return to earlier choices: the sites they keep are frozen, whichever they are.

(deftest metropolis-hastings-on-a-walk
  (let [[m] (exact-walk [0.8 1.9 2.7 4.1]) t (System/nanoTime)
        r (infer! infer/infer (mf/model (program "walk")) {:method :mh :iterations 400 :burn 100 :chains 2 :seed 5})]
    (report "mh" t r)
    (is (< (abs (- m (mean r))) 0.6))))

(deftest resample-move-on-a-walk
  (let [[m _ l] (exact-walk [0.8 1.9 2.7 4.1]) t (System/nanoTime)
        r (infer! infer/smc-infer (mf/model (program "walk")) 30 {:seed 2 :anchors :all :rejuvenate {:moves 1}})]
    (report "resample-move" t r)
    (is (< (abs (- m (mean r))) 0.4))
    (is (< (abs (- l (measure/log-marginal r))) 1.5))))

(def look-first
  "An SMCP3 step on the walk: draws the newest place again, now knowing what was seen
   there. The backward kernel is the walk's own step, so the weight becomes p(y | last x)."
  (let [newest (fn [choices] (dec (count (filter #(re-matches #"x\d+" (str %)) (keys choices)))))
        before (fn [choices i] (if (zero? i) 0.0 (choices (str "x" (dec i)))))]
    {:forward (fn [choices trace]
                (let [i (newest choices) y (get-in trace [:trace/entries (str "y" i) :value])
                      q (dist/normal (* 0.2 (+ (before choices i) (* 4.0 y))) (Math/sqrt 0.2)) x (dist/draw q)]
                  {:updates {(str "x" i) x} :log-q (dist/logpdf q x) :reverse (choices (str "x" i)) :log-jacobian 0.0}))
     :backward (fn [choices x] (dist/logpdf (dist/normal (before choices (newest choices)) 1.0) x))}))

(deftest smcp3-on-a-walk
  (let [[m _ l] (exact-walk [0.8 1.9 2.7 4.1]) start (program "walk")
        errors (fn [opts] (let [t (System/nanoTime)
                                rs (mapv #(infer! infer/smc-infer (mf/model start) 20 (assoc opts :seed %)) (range 6))]
                            (report (if (:smcp3 opts) "smcp3" "smc 20") t (peek rs))
                            (let [rms (fn [f] (Math/sqrt (/ (reduce + (map #(Math/pow (f %) 2) rs)) (count rs))))]
                              [(rms #(- l (measure/log-marginal %))) (rms #(- m (mean %)))])))
        plain (errors {}) informed (errors {:anchors :all :smcp3 look-first})]
    (println "errors of log evidence and mean" plain informed)
    (is (< (first informed) 0.4))
    (is (< (second informed) 0.3))))

(deftest a-core-set-of-programs
  (testing "each datum is a machine that scores parameters; only the core set stays"
    (let [r (java.util.Random. 4) ys (vec (repeatedly 24 #(+ 0.7 (.nextGaussian r))))
          v (/ 1.0 (inc (count ys))) m (* v (reduce + ys)) calls (atom 0) t (System/nanoTime)
          datum (fn [y] (atom (program "likelihood" (str y))))
          score (fn [[theta] d] (locking d (swap! calls inc)
                                         (let [q (e/resume (:k @d) theta {:once? true})] (reset! d q) (first (:args q)))))
          fit (scmc/scmc {:prior-sample #(vector (dist/draw (dist/normal 0.0 1.0)))
                          :prior-log-density (fn [[x]] (dist/logpdf (dist/normal 0.0 1.0) x))
                          :log-lik score :batches (map #(mapv datum %) (partition-all 4 ys))}
                         {:particles 100 :memory 6 :seed 1})
          xs (map first (map measure/get-value (measure/get-contexts fit)))]
      (println "core set secs" (/ (- (System/nanoTime) t) 1e9) "exact" m "estimate" (/ (reduce + xs) (count xs))
               "scored" @calls "core set" (count (:coreset fit)) (e/counts *host*))
      (is (<= (count (:coreset fit)) 6))
      (is (zero? (:freezes (e/counts *host*))))
      (is (< (abs (- m (/ (reduce + xs) (count xs)))) 0.15)))))

(deftest programs-that-draw-by-themselves
  (let [[m _ l] (exact-walk [0.8 1.9 2.7 4.1])
        go (fn [n seed] (infer! infer/smc-infer (mf/model (program "own")) n {:seed seed :resample-threshold ##Inf}))
        values #(mapv measure/get-value (measure/get-contexts %)) r (go 100 1)]
    (testing "every copy draws its own numbers"
      (is (< 20 (count (distinct (values r)))) "after the last resampling")
      (is (< (abs (- m (mean r))) 0.35))
      (is (< (abs (- l (measure/log-marginal r))) 1.0)))
    (when (System/getenv "INCREMENTAL")
      (testing "and with a seed for the kernel, the same ones again"
        (binding [*options* {:random-seed "1"}]
          (is (= (values (go 12 1)) (values (go 12 1))))
          (is (not= (values (go 12 1)) (values (go 12 2)))))))))

(deftest others-answer-other-questions
  (let [[m _ l] (exact-walk [0.8 1.9 2.7 4.1]) random (java.util.Random. 1) asked (atom 0)
        step (fn [_] (swap! asked inc) (Thread/sleep 5) (locking random (.nextGaussian random)))
        r (infer! infer/smc-infer (mf/model (program "asked") {:answers {"step" step}}) 60 {:seed 1 :resample-threshold ##Inf})]
    (is (= 240 @asked))
    (is (< (abs (- m (mean r))) 0.35))
    (is (< (abs (- l (measure/log-marginal r))) 1.0))
    (is (thrown? Exception (infer! infer/smc-infer (mf/model (program "asked")) 2 {:seed 1})))))

(deftest a-program-is-a-part-of-a-model
  (let [box (program "box")
        go (fn [x y] ((mf/model box {:answers {"where" (fn [] [x y])}})))
        model #(sp/task (let [theta (sample (dist/normal 0.0 1.0) :id :theta)
                              x1 (sp/with-path [:box 1] (sp/await (go theta 1.0)))
                              _ (observe (dist/normal (+ theta x1) 0.5) 2.0 :id :between)
                              x2 (sp/with-path [:box 2] (sp/await (go x1 1.5)))]
                          x2))
        near? (fn [r] (is (< (abs (- 1.4217 (mean r))) 0.2)))
        r (infer! infer/smc-infer model 100 {:seed 1 :resample-threshold ##Inf})]
    (near? r)
    (is (< (abs (- -3.9040 (measure/log-marginal r))) 0.6))
    (println "sites" (keys (measure/get-trace (first (measure/get-contexts r)))))
    (testing "Metropolis-Hastings goes back into a program, and what follows runs again"
      (near? (infer! infer/infer model {:method :mh :iterations 150 :burn 50 :chains 2 :seed 5})))))
