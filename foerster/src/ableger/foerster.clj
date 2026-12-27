(ns ableger.foerster
  "Programs in machines as Foerster models: their `sample` and `observe` are sites of the
   model, so every inference method that works on sites works on them.

   The inference decides what is copied. A particle that goes on in its own world, from a
   site the method did not keep for later forks, continues its running sandbox. Only a world
   that was forked, or a site that was kept, needs a frozen machine."
  (:require [ableger.effects :as effects]
            [org.replikativ.foerster.core :refer [sample observe]]
            [org.replikativ.foerster.effects :refer [factor]]
            [org.replikativ.foerster.dist :as dist]
            [org.replikativ.spindel.savepoint :as savepoint]
            [org.replikativ.spindel.core :as sp :refer [task defeffect]])
  (:import [java.lang.ref WeakReference]))

(def laws
  "What a program may name as the law of a site."
  {"normal" dist/normal "uniform" dist/uniform "flip" dist/flip "beta" dist/beta "gamma" dist/gamma
   "exponential" dist/exponential "poisson" dist/poisson "categorical" dist/categorical})

(defn- law [[name & parameters]]
  (if-let [make (get laws name)]
    (apply make parameters)
    (throw (ex-info (str "The program names an unknown law: " name) {:type ::unknown-law :law name}))))

(defn- kept?
  "Whether the inference kept the site just decided in `world`, to fork it later."
  [world]
  (let [{:trace/keys [entries order]} (sp/get-in-world world [:savepoint/trace])]
    (some? (:savepoint (get entries (peek order))))))

(defeffect answer
  [[{:keys [k owner]} value n opts] _ctx]
  (let [world (sp/current-world)
        ;; every particle has a seed, and what the program draws by itself follows from it
        seed (when-let [seed (savepoint/seed world)] (str (savepoint/derive-seed seed ::machine n)))
        once? (and owner (identical? world (.get ^WeakReference owner)) (not (kept? world)))
        owner (WeakReference. world)]
    [:external (fn [complete!]
                 (effects/resume-async k value (cond-> (assoc opts :once? once?) seed (assoc :seed seed))
                                       (fn ([q] (complete! (assoc q :owner owner))) ([e _] (complete! e true))))
                 nil)]))

(defeffect outside
  [[{:keys [k]} f args] _ctx]
  [:external (fn [complete!] (effects/run-async k #(apply f args) complete!) nil)])

(defn model
  "A Foerster model of the program that stands at `question`, from `ableger.effects/start`.
   Its value is what the program returns. `:answers` are functions {op f} for other questions of the
   program, such as a call of a language model: `(f & args)` runs on a thread of its own and may
   block. Every particle gets an answer of its own, and a method that goes back to before a question
   asks again: the answer is a draw from a law without a density. All other `opts` go to `ableger.effects/resume`."
  ([question] (model question nil))
  ([question {:keys [answers] :as opts}]
   (fn []
     (task
      (loop [{:keys [op args] :as q} question n 0]
        (case op
          "sample" (let [[l id] args
                         v (sample (law l) :id (or id n))]
                     (recur (answer q v n opts) (inc n)))
          "observe" (let [[l value id] args]
                      (observe (law l) value :id (or id n))
                      (recur (answer q nil n opts) (inc n)))
          "factor" (do (factor (double (first args)) :barrier true)
                       (recur (answer q nil n opts) (inc n)))
          "return" (first args)
          (if-let [f (get answers op)]
            ;; a site of its own: without one, particles that made no choice yet would share an answer
            (let [_ (sample (dist/uniform 0.0 1.0) :id [:asked n]) v (outside q f args)]
              (recur (answer q v n opts) (inc n)))
            (throw (ex-info (str "No model answers " op) {:type ::unknown-effect :op op})))))))))
