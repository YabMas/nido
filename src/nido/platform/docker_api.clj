(ns nido.platform.docker-api
  "What a request to the Docker Engine API may hold, as nido's Docker gates know it: each endpoint
   they pass, the parameters and the body it takes, and every key of that body, letter for letter.
   What is not written here is refused by name: the runtime reads more than any list of refusals
   holds, and reads it more loosely — Go's JSON takes a key in any letter case, keeps the last of a
   repeated one, and skips one it does not know.

   The lists are the API's 1.44 to 1.54, read from moby docker-v29.10.2 (`api/types`, and each
   route's handler in `daemon/server/router`), with the keys older clients still send. An older
   version in a path is refused: under it the runtime reads some of these keys otherwise. A newer
   key fails by its name until it is placed here.

   A key or a parameter is one of three: judged by the gate's own rules, free (a label's name, a
   variable, a port — a map whose keys are the caller's), or `:zero`: known, and refused where it
   holds anything but its zero value, which clients send for what they were not asked.

   HIDES the lists, how JSON is read, and how each refusal is worded."
  (:require [cheshire.core :as json]
            [cheshire.factory :as factory]
            [clojure.string :as str])
  (:import [java.io StringReader]
           [java.nio.charset StandardCharsets]))

;; ── JSON ─────────────────────────────────────────────────────────────────────

(def ^:private strict-json
  "A JSON reader that refuses a key an object holds twice, at any depth."
  (factory/make-json-factory {:strict-duplicate-detection true}))

(defn- json-text [^String s]
  (try
    (let [vs (binding [factory/*json-factory* strict-json] (doall (json/parsed-seq (StringReader. s))))]
      (if (= 1 (count vs)) {:value (first vs)} {:refused "it is not one JSON value"}))
    (catch Exception e
      {:refused (if-let [[_ k] (re-find #"Duplicate field '(.{0,80})'" (str (ex-message e)))]
                  (str "it repeats its key " k)
                  "it is no plain JSON")})))

(defn ^{:malli/schema [:=> [:cat :any] :map]}
  read-json
  "Bytes `b` as the one JSON value they hold, {:value v}, or {:refused why}: text that is not
   UTF-8, more or less than one value, a key repeated in one object, or anything JSON itself does
   not allow. Pure."
  [b]
  (let [s (String. ^bytes b StandardCharsets/UTF_8)]
    (if (java.util.Arrays/equals ^bytes b (.getBytes s StandardCharsets/UTF_8))
      (json-text s)
      {:refused "it is not UTF-8"})))

(defn ^{:malli/schema [:=> [:cat :any] :any]}
  json-bytes
  "Value `v` as the JSON a gate sends on, in its own encoding. Pure."
  [v]
  (.getBytes ^String (json/generate-string v) StandardCharsets/UTF_8))

;; ── the shapes of bodies ─────────────────────────────────────────────────────
;; A map names every key of a typed object. [:map s] is an object whose keys are the caller's,
;; [:list s] a list. A null passes everywhere: it is what a client sends for nothing.

(def ^:private endpoint-settings
  {"IPAMConfig" {"IPv4Address" :text "IPv6Address" :text "LinkLocalIPs" :zero}
   "Links" :zero "Aliases" [:list :text] "MacAddress" :text "GwPriority" :int
   ;; the runtime joins the network NetworkID names, whatever the key above it says
   "NetworkID" :zero
   ;; an option can set a sysctl of the network namespace
   "DriverOpts" :zero
   ;; what an inspect answers, sent back empty by a client that starts from one
   "EndpointID" :zero "Gateway" :zero "IPAddress" :zero "IPPrefixLen" :zero "IPv6Gateway" :zero
   "GlobalIPv6Address" :zero "GlobalIPv6PrefixLen" :zero "DNSNames" :zero})

(def ^:private mount
  {"Type" :text "Source" :text "Target" :text "ReadOnly" :bool "Consistency" :text
   "BindOptions" {"Propagation" [:one-of #{"" "private" "rprivate"}] "NonRecursive" :bool "CreateMountpoint" :bool
                  ;; a read-only bind whose submounts stay writable
                  "ReadOnlyNonRecursive" :zero "ReadOnlyForceRecursive" :bool}
   "VolumeOptions" {"NoCopy" :bool "Labels" [:map :text] "Subpath" :text
                    "DriverConfig" {"Name" :text "Options" [:map :text]}}
   "TmpfsOptions" {"SizeBytes" :int "Mode" :int "Options" [:list [:list :text]]}
   "ImageOptions" :zero "ClusterOptions" :zero})

(def ^:private host-config
  {;; judged by the gate's rules
   "Binds" [:list :text] "Mounts" [:list mount] "NetworkMode" :text "PidMode" :text "IpcMode" :text
   "UTSMode" :text "UsernsMode" :text "CgroupnsMode" :text "CgroupParent" :text "Privileged" :bool
   "PublishAllPorts" :bool "PortBindings" [:map [:list {"HostIp" :text "HostPort" :text}]]
   "CapAdd" [:list :text] "Capabilities" [:list :text] "Devices" [:list :any] "DeviceRequests" [:list :any]
   "DeviceCgroupRules" [:list :text] "SecurityOpt" [:list :text] "MaskedPaths" [:list :text]
   "ReadonlyPaths" [:list :text] "Runtime" :text "VolumesFrom" [:list :text] "VolumeDriver" :text
   "OomScoreAdj" :int "OomKillDisable" :bool
   ;; what a container may be given
   "ContainerIDFile" :text "AutoRemove" :bool "ConsoleSize" [:list :int] "CapDrop" [:list :text]
   "RestartPolicy" {"Name" :text "MaximumRetryCount" :int} "ReadonlyRootfs" :bool "Init" :bool
   "Dns" [:list :text] "DnsOptions" [:list :text] "DnsSearch" [:list :text] "ExtraHosts" [:list :text]
   "GroupAdd" [:list :text] "Tmpfs" [:map :text] "ShmSize" :int
   "Ulimits" [:list {"Name" :text "Soft" :int "Hard" :int}]
   "CpuShares" :int "NanoCpus" :int "CpuPeriod" :int "CpuQuota" :int "CpusetCpus" :text "CpusetMems" :text
   "Memory" :int "MemoryReservation" :int "MemorySwap" :int "MemorySwappiness" :int "PidsLimit" :int
   ;; a log driver has the runtime itself connect to an address the caller names: its own files alone
   "LogConfig" {"Type" [:one-of #{"" "json-file" "local" "none"}]
                "Config" {"max-size" :text "max-file" :text "compress" :text}}
   ;; known, and nobody's to ask
   "Annotations" :zero "Cgroup" :zero "Links" :zero "StorageOpt" :zero "Sysctls" :zero "Umask" :zero
   "Isolation" [:one-of #{"" "default"}]
   "BlkioWeight" :zero "BlkioWeightDevice" :zero "BlkioDeviceReadBps" :zero "BlkioDeviceWriteBps" :zero
   "BlkioDeviceReadIOps" :zero "BlkioDeviceWriteIOps" :zero "CpuRealtimePeriod" :zero "CpuRealtimeRuntime" :zero
   "KernelMemory" :zero "KernelMemoryTCP" :zero "CpuCount" :zero "CpuPercent" :zero
   "IOMaximumIOps" :zero "IOMaximumBandwidth" :zero})

(def ^:private bodies
  "The shape of each JSON body a gate reads."
  {:container-create
   {"Hostname" :text "Domainname" :text "User" :text "AttachStdin" :bool "AttachStdout" :bool "AttachStderr" :bool
    "ExposedPorts" [:map {}] "Tty" :bool "OpenStdin" :bool "StdinOnce" :bool "Env" [:list :text] "Cmd" [:list :text]
    "Healthcheck" {"Test" [:list :text] "Interval" :int "Timeout" :int "StartPeriod" :int "StartInterval" :int "Retries" :int}
    "ArgsEscaped" :bool "Image" :text "Volumes" [:map {}] "WorkingDir" :text "Entrypoint" [:list :text]
    "NetworkDisabled" :bool "MacAddress" :text "OnBuild" [:list :text] "Labels" [:map :text] "StopSignal" :text
    "StopTimeout" :int "Shell" [:list :text]
    "HostConfig" host-config
    "NetworkingConfig" {"EndpointsConfig" [:map endpoint-settings]}}
   :exec-create
   {"User" :text "Privileged" :bool "Tty" :bool "ConsoleSize" [:list :int] "AttachStdin" :bool "AttachStdout" :bool
    "AttachStderr" :bool "Detach" :bool "DetachKeys" :text "Env" [:list :text] "WorkingDir" :text "Cmd" [:list :text]}
   :exec-start {"Detach" :bool "Tty" :bool "ConsoleSize" [:list :int]}
   :volume-create {"Name" :text "Driver" :text "DriverOpts" [:map :text] "Labels" [:map :text] "ClusterVolumeSpec" :zero}
   :network-create
   {"Name" :text "CheckDuplicate" :bool "Driver" :text "Scope" [:one-of #{"" "local"}] "EnableIPv4" :bool "EnableIPv6" :bool
    ;; a subnet of the caller's becomes a route of the runtime host's
    "IPAM" {"Driver" [:one-of #{"" "default"}] "Options" :zero "Config" :zero}
    "Internal" :bool "Attachable" :bool "Ingress" :zero "ConfigOnly" :zero "ConfigFrom" {"Network" :zero}
    ;; a bridge's options name the host's interface, its gateway mode, the address its ports open on
    "Options" {"com.docker.network.driver.mtu" :text "com.docker.network.bridge.enable_icc" :text}
    "Labels" [:map :text]}
   :network-connect {"Container" :text "EndpointConfig" endpoint-settings}
   :network-disconnect {"Container" :text "Force" :bool}})

(defn- shown [v] (let [s (pr-str v)] (if (< 80 (count s)) (str (subs s 0 80) "…") s)))

(defn- shape-refusals [shape v path]
  (let [is (fn [ok? what] (if ok? [] [(str path " is not " what)]))]
    (cond
      (nil? v) []
      (= :any shape) []
      (= :text shape) (is (string? v) "text")
      (= :int shape) (is (integer? v) "a whole number")
      (= :bool shape) (is (boolean? v) "true or false")
      (= :zero shape) (if (or (false? v) (= "" v) (and (number? v) (zero? v)) (and (coll? v) (empty? v)))
                        []
                        [(str path " is refused: the gate passes it only unset, not " (shown v))])
      (map? shape) (if-not (map? v)
                     [(str path " is not an object")]
                     (mapcat (fn [[k x]]
                               (let [p (if (= "" path) k (str path "." k))]
                                 (if (contains? shape k)
                                   (shape-refusals (get shape k) x p)
                                   [(str "the gate knows no key " (shown p) " (Docker API 1.44 to 1.54, letter for letter)")])))
                             v))
      :else (let [[kind arg] shape]
              (case kind
                :one-of (is (contains? arg v) (str "one of " (str/join ", " (map pr-str (sort arg)))))
                :list (if (sequential? v)
                        (mapcat (fn [i x] (shape-refusals arg x (str path "[" i "]"))) (range) v)
                        [(str path " is not a list")])
                :map (if (map? v)
                       (mapcat (fn [[k x]] (shape-refusals arg x (str path "[" (shown k) "]"))) v)
                       [(str path " is not an object")]))))))

(defn ^{:malli/schema [:=> [:cat :keyword :any] [:vector :string]]}
  body-refusals
  "Why JSON value `v` is no body of `kind` (a body the endpoints name) a gate passes, or []: a key
   it does not know, spelled as it is, a value of another type, or one set that is passed only
   unset — each named by its path. Pure."
  [kind v]
  (if (map? v)
    (vec (shape-refusals (get bodies kind) v ""))
    ["its body is no JSON object"]))

;; ── endpoints ────────────────────────────────────────────────────────────────

(def ^:private filters [:json [:map :any]])
(def ^:private a-name #"[a-zA-Z0-9][a-zA-Z0-9_.-]*")

(def ^:private endpoints
  "Every endpoint a gate passes, [method path is body params]: `path` a pattern whose groups are
   what the path names; `is` what the gate judges it as; `body` :tar, :copied-tar, the kind of a JSON body, or
   nil for one that takes none; `params` {name rule}."
  [["GET" #"/_ping" :pass nil {}]
   ["HEAD" #"/_ping" :pass nil {}]
   ["GET" #"/version" :pass nil {}]
   ["GET" #"/info" :pass nil {}]
   ["GET" #"/events" :pass nil {"since" :text "until" :text "filters" filters}]
   ["GET" #"/images/json" :pass nil {"all" :bool "digests" :bool "shared-size" :bool "manifests" :bool "identity" :bool
                                     "filters" filters "filter" :zero}]
   ["GET" #"/images/(.+)/json" :pass nil {"manifests" :bool "platform" :text}]
   ["GET" #"/images/(.+)/history" :pass nil {"platform" :text}]
   ["POST" #"/images/create" :pass nil {"fromImage" :text "tag" :text "platform" :text
                                        ;; an import: the runtime would fetch fromSrc from the host's network
                                        "fromSrc" :zero "repo" :zero "message" :zero "changes" :zero}]
   ["POST" #"/images/(.+)/tag" :image-tag nil {"repo" :text "tag" :text "force" :zero}]
   ["DELETE" #"/images/(.+)" :image-delete nil {"force" :bool "noprune" :bool "platforms" :zero}]
   ["POST" #"/build" :pass :tar
    {"dockerfile" :text "t" :text "target" :text "platform" :text "networkmode" :text "extrahosts" :text
     "q" :bool "nocache" :bool "rm" :bool "forcerm" :bool "pull" :bool
     "memory" :int "memswap" :int "cpushares" :int "cpuperiod" :int "cpuquota" :int "cpusetcpus" :text "cpusetmems" :text
     "shmsize" :int "buildargs" [:json [:map :text]] "labels" [:json [:map :text]] "cachefrom" [:json [:list :text]]
     "version" [:one-of #{"" "1" "2"}] "session" :text "buildid" :text
     ;; judged by the gate's rules, which say why
     "remote" :text
     "cgroupparent" :zero "securityopt" :zero "ulimits" :zero "squash" :zero "outputs" :zero
     "isolation" [:one-of #{"" "default"}]}]
   ["POST" #"/session" :hijack nil {}]
   ["POST" #"/grpc" :hijack nil {}]
   ["GET" #"/containers/json" :list nil {"all" :bool "size" :bool "limit" :int "filters" filters "since" :zero "before" :zero}]
   ["POST" #"/containers/create" :create :container-create {"name" a-name "platform" :text}]
   ["GET" #"/containers/([^/]+)/(json)" :container nil {"size" :bool}]
   ["GET" #"/containers/([^/]+)/(top)" :container nil {"ps_args" #"(-o [a-z,]+|-ef)?"}]
   ["GET" #"/containers/([^/]+)/(stats)" :container nil {"stream" :bool "one-shot" :bool}]
   ["GET" #"/containers/([^/]+)/(logs)" :container nil {"follow" :bool "stdout" :bool "stderr" :bool "since" :text "until" :text
                                                        "timestamps" :bool "tail" :text "details" :bool}]
   ["GET" #"/containers/([^/]+)/(changes)" :container nil {}]
   ["POST" #"/containers/([^/]+)/(start)" :container nil {"detachKeys" :text "checkpoint" :zero "checkpoint-dir" :zero}]
   ["POST" #"/containers/([^/]+)/(stop|restart)" :container nil {"t" :int "signal" :text}]
   ["POST" #"/containers/([^/]+)/(kill)" :container nil {"signal" :text}]
   ["POST" #"/containers/([^/]+)/(wait)" :container nil {"condition" [:one-of #{"" "not-running" "next-exit" "removed"}]}]
   ["POST" #"/containers/([^/]+)/(attach)" :container-hijack nil {"stream" :bool "stdin" :bool "stdout" :bool "stderr" :bool
                                                                  "logs" :bool "detachKeys" :text}]
   ["POST" #"/containers/([^/]+)/(resize)" :container nil {"h" :int "w" :int}]
   ["POST" #"/containers/([^/]+)/(rename)" :container nil {"name" a-name}]
   ;; docker cp, both ways: a tar of what lies at a path of the container's own
   ["HEAD" #"/containers/([^/]+)/(archive)" :container nil {"path" :text}]
   ["GET" #"/containers/([^/]+)/(archive)" :container nil {"path" :text}]
   ["PUT" #"/containers/([^/]+)/(archive)" :container :copied-tar {"path" :text "noOverwriteDirNonDir" :bool "copyUIDGID" :bool}]
   ["DELETE" #"/containers/([^/]+)" :container nil {"force" :bool "v" :bool "link" :zero}]
   ["POST" #"/containers/([^/]+)/exec" :exec-create :exec-create {}]
   ["POST" #"/exec/([^/]+)/start" :exec-hijack :exec-start {}]
   ["POST" #"/exec/([^/]+)/resize" :exec nil {"h" :int "w" :int}]
   ["GET" #"/exec/([^/]+)/json" :exec nil {}]
   ["GET" #"/volumes" :pass nil {"filters" filters}]
   ["GET" #"/volumes/([^/]+)" :pass nil {}]
   ["POST" #"/volumes/create" :volume-create :volume-create {}]
   ["DELETE" #"/volumes/([^/]+)" :volume-delete nil {"force" :bool}]
   ["GET" #"/networks" :pass nil {"filters" filters}]
   ["GET" #"/networks/([^/]+)" :pass nil {"verbose" :bool "scope" :text}]
   ["POST" #"/networks/create" :network-create :network-create {}]
   ["POST" #"/networks/([^/]+)/connect" :network-connect :network-connect {}]
   ["POST" #"/networks/([^/]+)/disconnect" :network-connect :network-disconnect {}]
   ["DELETE" #"/networks/([^/]+)" :network-delete nil {}]])

(defn ^{:malli/schema [:=> [:cat :string] :map]}
  split-version
  "Path `path` as {:version \"/v1.47\" or \"\" :path the rest}, or {:refused why} for a version of
   the API older than the lists here. Pure."
  [path]
  (if-let [[_ v minor p] (re-matches #"(/v1\.(\d{1,3}))(/.*)" path)]
    (if (<= 44 (parse-long minor))
      {:version v :path p}
      {:refused (str "Docker API 1." minor " is older than the gate reads (1.44)")})
    {:version "" :path path}))

(defn ^{:malli/schema [:=> [:cat :string :string] [:maybe :map]]}
  endpoint
  "The endpoint a request of `method` on `path` (its version apart) reaches, {:is keyword, what the
   gate judges it as; :names [what the path names …] :body :params :hijack? whether the runtime may
   take its connection over}, or nil for one no gate passes. Pure."
  [method path]
  (some (fn [[m re is body params]]
          (when-let [hit (and (= m method) (re-matches re path))]
            {:is (get {:container-hijack :container :exec-hijack :exec :hijack :pass} is is)
             :names (if (vector? hit) (vec (rest hit)) [])
             :body body :params params
             :hijack? (contains? #{:container-hijack :exec-hijack :hijack} is)}))
        endpoints))

(defn- param-refusal [rule k v]
  (let [ok? (fn [t what] (when-not t (str "parameter " k " is not " what ": " (shown v))))]
    (cond
      (= :text rule) nil
      ;; the runtime reads any other word as true
      (= :bool rule) (ok? (#{"" "0" "1" "true" "false"} v) "1, 0, true or false")
      (= :int rule) (ok? (or (= "" v) (re-matches #"-?\d{1,18}" v)) "a whole number")
      (= :zero rule) (when-not (#{"" "0" "false" "null" "[]" "{}"} v)
                       (str "parameter " k " is refused: the gate passes it only unset, not " (shown v)))
      (instance? java.util.regex.Pattern rule) (ok? (or (= "" v) (re-matches rule v)) "plain")
      (= :one-of (first rule)) (ok? (contains? (second rule) v) (str "one of " (str/join ", " (map pr-str (sort (second rule))))))
      (= :json (first rule)) (when-not (= "" v)
                               (let [{:keys [value refused]} (json-text v)]
                                 (if refused
                                   (str "parameter " k " is refused: " refused)
                                   (first (shape-refusals (second rule) value (str "parameter " k)))))))))

(defn ^{:malli/schema [:=> [:cat :map :map] [:vector :string]]}
  param-refusals
  "Why the parameters `params` of a request for endpoint `e` (`endpoint`) are refused, or []: one
   the gate does not know there, or a value it does not pass. Pure."
  [e params]
  (vec (keep (fn [[k v]]
               (if-let [rule (get (:params e) k)]
                 (param-refusal rule k v)
                 (str "the gate knows no parameter " (shown k) " here")))
             params)))
