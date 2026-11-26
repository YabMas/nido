(ns nido.coordinator.source.registry
  "Plugin registry for event sources. Sources register themselves at load
   time; the coordinator looks up by :type and calls :start! per distinct
   source-config. See spec §Plugin contract."
  (:require
   [clojure.string :as str]
   [nido.coordinator.source.queue :as queue])
  (:import (java.security MessageDigest)))

(defonce ^:private !registry (atom {}))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  register-source!
  "Register a source plugin. Idempotent (a re-registration replaces the
   previous entry — useful for REPL development)."
  [{:keys [type schema events start!] :as src}]
  (assert (keyword? type)        "source :type must be a keyword")
  (assert (some? schema)         "source :schema is required")
  (assert (some? events)         "source :events is required")
  (assert (fn? start!)           "source :start! must be a function")
  (swap! !registry assoc type (select-keys src [:schema :events :start!]))
  type)

(defn ^{:malli/schema [:=> [:cat :keyword] [:maybe :map]]}
  lookup [type] (get @!registry type))

(defn- sha1-hex [^String s]
  (let [md (MessageDigest/getInstance "SHA-1")
        bs (.digest md (.getBytes s "UTF-8"))]
    (str/join (map #(format "%02x" %) bs))))

(defn ^{:malli/schema [:=> [:cat :SourceConfig] :string]}
  config-hash
  "Stable 12-hex-char hash of a source-config map. :type is stripped before
   hashing so the hash identifies the source-instance, not the source type."
  [source-config]
  (let [stripped  (dissoc source-config :type)
        canonical (pr-str (into (sorted-map) stripped))]
    (subs (sha1-hex canonical) 0 12)))

(defn- event-problem
  "Why `event` is not an event the queue may trust, or nil when it is one: a registered :type, a
   :source-config map, a non-blank string :event-id and a :payload map."
  [event]
  (cond
    (not (map? event))                                    :not-a-map
    (not (and (keyword? (:type event)) (lookup (:type event)))) :unregistered-type
    (not (map? (:source-config event)))                   :no-source-config
    (not (and (string? (:event-id event)) (not (str/blank? (:event-id event))))) :no-event-id
    (not (map? (:payload event)))                         :no-payload))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  admission-key
  "The key the queue admits `event` under: its source type, its source-config's hash and a hash of
   its event id — so each (source-config, event id) is taken once, and instances of different
   configs observing one change each take their own."
  [{:keys [type source-config event-id]}]
  (str "b-" (name type) "-" (config-hash source-config) "-" (subs (sha1-hex event-id) 0 24)))

(defn ^{:malli/schema [:=> [:cat :map] [:enum :delivered :duplicate :rejected :failed]]}
  emit-broadcast!
  "Deliver one event — the function every source adapter is handed. This is where an adapter's
   event becomes trusted: it is checked against the event shape ({:type :source-config :event-id
   :payload}) and admitted once per (source-config, event id). Answers, without throwing:
     :delivered — written durably to the queue;
     :duplicate — its identity was already taken, and nothing was written;
     :rejected  — malformed, and kept in the queue's quarantine for a person to read;
     :failed    — nothing durable was written; the adapter neither acks nor advances past it."
  [event]
  (try
    (if-let [problem (event-problem event)]
      (try (queue/quarantine! event problem) :rejected
           (catch Exception _ :failed))
      (queue/admit! (admission-key event)
                    {:id        (:event-id event)
                     :broadcast (select-keys event [:type :source-config :payload])}))
    (catch Throwable _ :failed)))
