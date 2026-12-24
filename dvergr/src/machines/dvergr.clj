(ns machines.dvergr
  "The programs of a Dvergr room's shell in a machine.

   The machine belongs to the world of the room, like its files: what a command starts is
   there for the next one, and a fork of the room, such as a Run or an attempt of a search,
   goes on with a copy of its own."
  (:require [clojure.java.io :as io]
            [dvergr.agent.process :as process]
            [dvergr.intake.jail :as jail]
            [machines.effects :as effects]
            [machines.shell :as shell]
            [org.replikativ.spindel.core :as spindel])
  (:import [java.io ByteArrayOutputStream InputStream OutputStream]))

(def ^:private place [:machines/session])

(defn- session!
  "The session of `world`, opened by `open` when it and what it was forked from had none.
   Commands of one world take turns."
  [world open]
  (:session (get-in (spindel/update-in-world! world place #(or % {:lock (Object.) :session (delay (open))})) place)))

(defn- stopped [turn] (and turn (process/aborted? turn)))

(defn- say! [sink ^bytes bs]
  (when (instance? OutputStream sink) (.write ^OutputStream sink bs) (.flush ^OutputStream sink)))

(defn- input ^bytes [in]
  (if (instance? InputStream in)
    (let [out (ByteArrayOutputStream.)] (io/copy in out) (.toByteArray out))
    (byte-array 0)))

(defn- run!*
  [world open {:keys [binds reads dir env in out err timeout-ms]} argv]
  (when (seq reads)
    (throw (ex-info "Installed packages do not reach a machine yet" {:type ::packages})))
  (let [[[root at]] binds turn process/*current-process* given (input in)
        _ (session! world open)
        lock (:lock (spindel/get-in-world world place))]
    (locking lock
      (let [before (:session (spindel/get-in-world world place))
            ;; a delay until its first use, so that a room without programs has no machine
            session (if (delay? before) @before before)
            work (future (shell/run session {:root root :at at :dir dir :env env :in given
                                             :ms (or timeout-ms jail/default-timeout-ms) :skip jail/build-directories}
                                    argv))]
        (loop []
          (let [r (deref work 100 nil)]
            (cond
              r (do (spindel/update-in-world! world place assoc :session (:session r))
                    (say! out (:out r)) (say! err (:err r))
                    (:exit r))
              ;; what the command did so far is not in the world: the session before it stays
              (stopped turn) (do (future-cancel work) 130)
              :else (recur))))))))

(defn runner
  "The `:run` of jail settings for `world`. `host` is a `machines.effects` host, `base` the
   answer of `machines.shell/base!`."
  [host base world]
  (partial run!* world #(shell/open host base)))

(defn register!
  "Let every room run `commands` in a machine of its own. `jail/unregister!` ends that."
  [host base commands]
  (jail/register! ::machines (fn [{:keys [world]}] {:commands commands :run (runner host base world)})))

(defn session
  "What the programs of `world` stand at now, a value, or nil when none ran. It outlives the
   world."
  [world]
  (let [s (:session (spindel/get-in-world world place))] (when-not (delay? s) s)))

(defn continue!
  "Let the programs of `world` go on from `session`, for a world that starts at the files that
   belong to it."
  [world session]
  (spindel/update-in-world! world place (constantly {:lock (Object.) :session session}))
  nil)
