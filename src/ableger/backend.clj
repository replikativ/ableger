(ns ableger.backend
  "Machine operations used by ableger.effects. Each host uses one backend.
   The caller owns the runtime and closes it after its hosts."
  (:require [ableger.gvisor :as gvisor]))

(defprotocol Backend
  (start! [backend opts]
    "Start a program and return a live machine with :in and :out byte streams.
     Reject unsupported requirements before starting the program.")
  (freeze! [backend live]
    "Return an independently owned snapshot of a waiting machine. Leave it live.
     Report a vanished machine with ::reason :lost or exhausted storage with
     ::reason :no-disk in exception data. Other failures must leave it usable.")
  (restore! [backend snapshot]
    "Start an independent live copy. The snapshot may be restored concurrently.")
  (end! [backend live]
    "End the machine and unblock any pending I/O, including on timeout.")
  (discard! [backend snapshot]
    "Release the snapshot. Live copies and other snapshots must stay usable.")
  (resource-error [backend live]
    "An exception if the machine was killed by its account, otherwise nil."))

(defrecord GVisor [runtime]
  Backend
  (start! [_ opts] (gvisor/start-live! runtime opts))
  (restore! [_ snapshot] (gvisor/continue-live! runtime snapshot))
  (end! [_ live] (gvisor/end! runtime live))
  (discard! [_ snapshot] (gvisor/discard! runtime snapshot))
  (resource-error [_ live]
    (when (gvisor/killed? runtime (:id live))
      (ex-info "The program was ended: its account may not hold more memory" {:type ::gvisor/memory})))
  (freeze! [_ live]
    (try (gvisor/freeze-live! runtime live)
         (catch clojure.lang.ExceptionInfo e
           (let [reason (case (:type (ex-data e))
                          ::gvisor/no-disk :no-disk
                          ::gvisor/runtime (when-not (gvisor/running? runtime (:id live)) :lost)
                          nil)]
             (if reason
               (throw (ex-info (.getMessage e) (assoc (ex-data e) ::reason reason) e))
               (throw e)))))))
