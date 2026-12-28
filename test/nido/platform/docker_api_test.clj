(ns nido.platform.docker-api-test
  "What nido's gates know of the Docker API is a list of what passes, letter for letter: what is not
   on it is refused by its name."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.docker-api :as api]))

(defn- bytes-of [^String s] (.getBytes s "UTF-8"))

(deftest json-is-read-one-way-or-refused
  (is (= {:value {"a" [1 nil {"b" true}]}} (api/read-json (bytes-of "{\"a\":[1,null,{\"b\":true}]}"))))
  (doseq [s ["" "{\"a\":1,\"a\":2}" "{\"a\":{\"b\":1,\"\\u0062\":2}}" "[{\"a\":1,\"a\":1}]" "{} {}" "{}]" "{\"a\":1,}" "{a:1}"
             "/**/{}" "{\"a\":NaN}" "{\"a\":01}" "\ufeff{}" "{\"a\":" (apply str (repeat 2000 "["))]]
    (is (string? (:refused (api/read-json (bytes-of s)))) (pr-str (subs s 0 (min 40 (count s))))))
  (doseq [k [(apply str (repeat 81 "k")) (apply str (repeat 500 "k")) "it's"]]
    (is (= (str "it repeats its key " k) (:refused (api/read-json (bytes-of (str "{\"" k "\":1,\"" k "\":2}"))))) "by its name, whole"))
  (is (string? (:refused (api/read-json (byte-array [123 34 -1 34 58 49 125])))) "not UTF-8"))

(deftest a-key-is-known-letter-for-letter-at-every-depth
  (let [why #(api/body-refusals :container-create %)]
    (is (= [] (why {"Image" "x" "Labels" {"any" "label"} "HostConfig" {"Binds" nil "PortBindings" {"80/tcp" [{"HostIp" "127.0.0.1" "HostPort" ""}]}}
                    "NetworkingConfig" {"EndpointsConfig" {"default" {"IPAMConfig" nil "Links" nil "MacAddress" ""}}}})))
    (doseq [[path m] {"image" {"image" "x"} "HostConfig.privileged" {"HostConfig" {"privileged" true}}
                      "HostConfig.Mounts[0].source" {"HostConfig" {"Mounts" [{"source" "/"}]}}
                      "HostConfig.Mounts[0].VolumeOptions.driverConfig" {"HostConfig" {"Mounts" [{"VolumeOptions" {"driverConfig" {}}}]}}
                      ;; a letter Go folds with s
                      "Ho\u017ftConfig" {"Ho\u017ftConfig" {}}}]
      (is (some #(str/includes? % (pr-str path)) (why m)) path))
    (testing "a value is of its key's type"
      (doseq [m [{"HostConfig" []} {"HostConfig" {"Privileged" 1}} {"HostConfig" {"Binds" "/:/h"}} {"HostConfig" {"Memory" "1g"}}
                 {"HostConfig" {"Memory" 1.5}} {"Env" [1]} {"Labels" {"a" {}}} {"Volumes" {"/x" {"y" 1}}}]]
        (is (seq (why m)) (pr-str m))))
    (testing "what is known and nobody's to ask passes only unset"
      (doseq [k ["Links" "Sysctls" "StorageOpt" "Annotations" "BlkioDeviceReadBps" "CpuRealtimeRuntime" "Cgroup" "KernelMemory"]]
        (doseq [v [nil false 0 "" [] {}]] (is (= [] (why {"HostConfig" {k v}})) (pr-str k v)))
        (doseq [v [true 1 "x" ["x"] {"x" "y"}]] (is (some #(str/includes? % (str "HostConfig." k)) (why {"HostConfig" {k v}})) (pr-str k v))))))
  (is (seq (api/body-refusals :network-create {"Name" "ci-n" "IPAM" {"Config" [{"Subnet" "8.8.8.0/24"}]}})) "a subnet is a route of the host's")
  (is (seq (api/body-refusals :network-create {"Name" "ci-n" "Options" {"com.docker.network.bridge.gateway_mode_ipv4" "routed"}})))
  (is (seq (api/body-refusals :volume-create {"ClusterVolumeSpec" {"Group" "x"}})))
  (is (seq (api/body-refusals :container-create []))))

(deftest a-parameter-is-known-at-its-route
  (let [why (fn [method path params] (api/param-refusals (api/endpoint method path) params))]
    (is (= [] (why "POST" "/build" {"t" "x" "rm" "1" "buildargs" "{\"A\":\"b\"}" "ulimits" "null" "shmsize" "0" "version" "2"})))
    (is (= [] (why "GET" "/containers/x/top" {"ps_args" "-o pid"})))
    (doseq [[m p q] [["POST" "/build" {"T" "x"}] ["POST" "/build" {"rm" "yes"}] ["POST" "/build" {"buildargs" "{\"A\":1}"}]
                     ["POST" "/build" {"labels" "{\"a\":\"b\",\"a\":\"c\"}"}] ["POST" "/build" {"cgroupparent" "x"}]
                     ["POST" "/images/create" {"fromSrc" "-"}] ["POST" "/containers/x/start" {"checkpoint-dir" "/etc"}]
                     ["DELETE" "/images/nido:x" {"force" "yes"}] ["GET" "/_ping" {"x" "1"}]
                     ["POST" "/containers/create" {"name" "/nido-c1-core"}] ["GET" "/containers/x/top" {"ps_args" "-C /etc/x"}]
                     ["GET" "/containers/json" {"filters" "[]"}] ["GET" "/events" {"filters" "{\"a\":1,\"a\":2}"}]]]
      (is (= 1 (count (why m p q))) (pr-str m p q)))))

(deftest an-endpoint-is-reached-by-one-path-and-an-old-version-by-none
  (is (= {:version "/v1.47" :path "/_ping"} (api/split-version "/v1.47/_ping")))
  (is (= {:version "" :path "/_ping"} (api/split-version "/_ping")))
  (is (:refused (api/split-version "/v1.40/containers/create")) "under it, a read-only bind's submounts are writable")
  (doseq [[m p] [["GET" "/v1/_ping"] ["GET" "/v1.47"] ["POST" "/containers/x/archive"] ["POST" "/containers/x/update"]
                 ["GET" "/containers/x/attach/ws"] ["POST" "/images/load"] ["POST" "/images/x/push"] ["PUT" "/volumes/x"]]]
    (is (nil? (api/endpoint m p)) (str m " " p))))
