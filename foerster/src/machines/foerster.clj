(ns machines.foerster
  "Programs in machines as Foerster models: their `sample` and `observe` are sites of the
   model, so every inference method that works on sites works on them.

   The inference decides what is copied. A particle that goes on in its own world, from a
   site the method did not keep for later forks, continues its running sandbox. Only a world
   that was forked, or a site that was kept, needs a frozen machine."
  (:require [machines.effects :as effects]
            [org.replikativ.foerster.core :refer [sample observe]]
            [org.replikativ.foerster.dist :as dist]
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
  [[{:keys [k owner]} value opts] _ctx]
  (let [world (sp/current-world)
        once? (and owner (identical? world (.get ^WeakReference owner)) (not (kept? world)))
        owner (WeakReference. world)]
    [:external (fn [complete!]
                 (effects/resume-async k value (assoc opts :once? once?)
                                       (fn ([q] (complete! (assoc q :owner owner))) ([e _] (complete! e true))))
                 nil)]))

(defn model
  "A Foerster model of the program that stands at `question`, from `machines.effects/start`.
   Its value is what the program returns. `opts` go to `machines.effects/resume`."
  ([question] (model question nil))
  ([question opts]
   (fn []
     (task
      (loop [{:keys [op args] :as q} question n 0]
        (case op
          "sample" (let [[l id] args
                         v (sample (law l) :id (or id n))]
                     (recur (answer q v opts) (inc n)))
          "observe" (let [[l value id] args]
                      (observe (law l) value :id (or id n))
                      (recur (answer q nil opts) (inc n)))
          "return" (first args)
          (throw (ex-info (str "No model answers " op) {:type ::unknown-effect :op op}))))))))
