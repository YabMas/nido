(ns nido.platform.docker-gate-test
  "nido's Docker gate decides from what it reads: which endpoints it passes, which creates it
   refuses and why, which containers are its own, and how a CI create's binds become mounts of the
   code volume."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.platform.docker-gate :as gate]))

(declare with-gate json-answer ask post runtime! known)

(def ^:private clutch-cfg {:mode :clutch :clutch "c1" :binds ["/nido/home"]})
(def ^:private ci-cfg {:mode :ci :clutch "c1" :code-volume "nido-c1-code" :code-root "/nido/code"
                       :root "/nido/code/brian-worktrees/w1" :owner "c1:/nido/code/brian-worktrees/w1"
                       :owners {"volumes" {"ci-pgdata" {:exists? false}}}})

(defn- job-create [& [hc labels]]
  {"Image" "nido:abc" "Labels" (merge {"nido.enclosure" "nido-ctr-0123456789abcdef" "nido.clutch" "c1"} labels)
   "HostConfig" (merge {"Mounts" [{"Type" "volume" "Source" "nido-c1-home" "Target" "/nido/home"}
                                  {"Type" "tmpfs" "Target" "/nido/user"}]}
                       hc)})

(deftest endpoints-pass-only-where-the-allowlist-names-them
  (is (= {:pass true} (gate/decide "GET" "/v1.47/_ping")))
  (is (= {:pass true} (gate/decide "POST" "/v1.47/build")) "a build streams through")
  (is (= {:pass true} (gate/decide "POST" "/session")) "BuildKit's session")
  (is (= {:pass true} (gate/decide "POST" "/v1.47/images/create")))
  (is (= {:list true} (gate/decide "GET" "/v1.47/containers/json")))
  (is (= {:create true} (gate/decide "POST" "/v1.47/containers/create")))
  (is (= {:container "abc" :action "kill"} (gate/decide "POST" "/v1.47/containers/abc/kill")))
  (is (= {:container "abc" :action "delete"} (gate/decide "DELETE" "/v1.47/containers/abc")))
  (is (= {:container "abc" :action "json"} (gate/decide "GET" "/v1.47/containers/abc/json")))
  (is (= {:exec "e1"} (gate/decide "POST" "/v1.47/exec/e1/start")))
  (is (= {:volume-delete "ci-v"} (gate/decide "DELETE" "/v1.47/volumes/ci-v")) "a removal it checks first")
  (is (= {:network-delete "ci-n"} (gate/decide "DELETE" "/v1.47/networks/ci-n")))
  (testing "what reaches past a container is refused"
    (doseq [[m p] [["POST" "/v1.47/containers/abc/archive"] ["POST" "/v1.47/containers/abc/update"]
                   ["POST" "/v1.47/commit"] ["POST" "/v1.47/images/prune"] ["POST" "/v1.47/swarm/init"]
                   ["POST" "/v1.47/plugins/pull"] ["POST" "/v1.47/volumes/prune"] ["POST" "/v1.47/networks/prune"]
                   ["GET" "/v1.47/containers/abc/export"] ["POST" "/v1.47/auth"]]]
      (is (:refuse (gate/decide m p)) (str m " " p)))))

(deftest the-runtimes-cgroup-tree-is-bound-read-only-only
  (let [cfg (assoc clutch-cfg :binds ["/sys/fs/cgroup"])
        ro  {"Mounts" [{"Type" "bind" "Source" "/sys/fs/cgroup" "Target" "/nido/host-cgroup" "ReadOnly" true}]}]
    (is (= [] (gate/create-refusals cfg (job-create ro) {})))
    (is (= [] (gate/create-refusals cfg (job-create {"Binds" ["/sys/fs/cgroup:/nido/host-cgroup:ro"]}) {}))))
  (doseq [hc [{"Mounts" [{"Type" "bind" "Source" "/sys/fs/cgroup" "Target" "/nido/host-cgroup"}]}
              {"Binds" ["/sys/fs/cgroup:/nido/host-cgroup"]}
              {"Binds" ["/sys/fs/cgroup/nido.slice:/x:rw"]}]]
    (is (some #(str/includes? % "read-only") (gate/create-refusals (assoc clutch-cfg :binds ["/sys/fs/cgroup"]) (job-create hc) {}))
        (pr-str hc))))

(deftest a-jobs-create-passes-and-every-escalation-is-refused
  (is (= [] (gate/create-refusals clutch-cfg (job-create) {})) "a Job's container as the driver makes it")
  (is (= [] (gate/create-refusals clutch-cfg (job-create {"Binds" ["nido-c1-code:/nido/code" "/nido/home/x:/x:ro"]}) {}))
      "a named volume, and a bind under an allowed path")
  (doseq [[what hc] [["privileged" {"Privileged" true}]
                     ["capabilities" {"CapAdd" ["SYS_ADMIN"]}]
                     ["network" {"NetworkMode" "host"}]
                     ["network" {"NetworkMode" "container:nido-core"}]
                     ["pid" {"PidMode" "host"}]
                     ["ipc" {"IpcMode" "host"}]
                     ["uts" {"UTSMode" "host"}]
                     ["user namespace" {"UsernsMode" "host"}]
                     ["cgroup" {"CgroupnsMode" "host"}]
                     ["devices" {"Devices" [{"PathOnHost" "/dev/kvm"}]}]
                     ["unconfined" {"SecurityOpt" ["seccomp=unconfined"]}]
                     ["volumes" {"VolumesFrom" ["nido-core"]}]
                     ["outside" {"Binds" ["/var/run/docker.sock:/var/run/docker.sock"]}]
                     ["outside" {"Binds" ["/nido/home/../etc:/etc"]}]
                     ["outside" {"Mounts" [{"Type" "bind" "Source" "/" "Target" "/host"}]}]
                     ["only bind" {"Mounts" [{"Type" "npipe" "Source" "x" "Target" "/x"}]}]]]
    (let [why (gate/create-refusals clutch-cfg (job-create hc) {})]
      (is (seq why) (pr-str hc))
      (is (some #(str/includes? % what) why) (pr-str [hc why]))))
  (testing "its labels name it the clutch's"
    (is (seq (gate/create-refusals clutch-cfg (assoc (job-create) "Labels" {}) {})))
    (is (seq (gate/create-refusals clutch-cfg (job-create nil {"nido.clutch" "other"}) {}))
        "another clutch's is not this gate's to create")
    (is (seq (gate/create-refusals (dissoc clutch-cfg :clutch) (job-create nil {"nido.clutch" "other"}) {}))
        "a gate that names no clutch creates nothing")))

(deftest the-gate-acts-only-on-its-own-containers
  (is (gate/own-container? clutch-cfg {"Name" "/nido-ctr-x" "Config" {"Labels" {"nido.clutch" "c1"}}}))
  (is (not (gate/own-container? clutch-cfg {"Name" "/nido-c1-core" "Config" {"Labels" {"nido.clutch" "c2"}}})))
  (is (not (gate/own-container? clutch-cfg {"Name" "/postgres" "Config" {"Labels" {}}})))
  (is (not (gate/own-container? clutch-cfg nil)) "one the runtime does not know")
  (is (not (gate/own-container? (dissoc clutch-cfg :clutch) {"Name" "/x" "Config" {"Labels" {"nido.build" "b" "nido.clutch" "c1"}}}))
      "none, for a gate naming no clutch: every container of nido's images inherits a nido.* label")
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"names the clutch" (gate/serve! {:port 0 :mode :clutch})))
  (is (gate/own-container? ci-cfg {"Name" "/ci-pg" "Config" {"Labels" {gate/owner-label "c1:/nido/code/brian-worktrees/w1"}}}))
  (is (not (gate/own-container? ci-cfg {"Name" "/ci-pg" "Config" {"Labels" {}}})) "a ci-* container no asker's")
  (is (not (gate/own-container? ci-cfg {"Name" "/ci-pg" "Config" {"Labels" {gate/owner-label "c1:/nido/code/brian-worktrees/w2"}}}))
      "another session's CI container")
  (is (not (gate/own-container? ci-cfg {"Name" "/nido-c1-core" "Config" {"Labels" {"nido.clutch" "c1"}}}))
      "a CI gate sees no container of the clutch's"))

(deftest a-ci-create-is-named-ci-bound-under-its-checkout-and-rewritten-onto-the-code-volume
  (let [body {"Image" "postgres:17"
              "HostConfig" {"Binds" ["/nido/code/brian-worktrees/w1/resources/db:/docker-entrypoint-initdb.d:ro"
                                     "ci-pgdata:/var/lib/postgresql/data"]
                            "Mounts" [{"Type" "bind" "Source" "/nido/code/brian-worktrees/w1/target" "Target" "/out"}]}}]
    (is (= [] (gate/create-refusals ci-cfg body {"name" "ci-pg"})))
    (is (some #(str/includes? % "ci-") (gate/create-refusals ci-cfg body {"name" "pg"})) "only under a ci-* name")
    (is (some #(str/includes? % "outside")
              (gate/create-refusals ci-cfg (assoc-in body ["HostConfig" "Binds"] ["/nido/home:/h"]) {"name" "ci-x"}))
        "nothing outside the checkout")
    (is (some #(str/includes? % "outside")
              (gate/create-refusals ci-cfg (assoc-in body ["HostConfig" "Binds"] ["/nido/code/brian-worktrees/w2:/w"]) {"name" "ci-x"}))
        "not another worktree beside it")
    (is (seq (gate/create-refusals ci-cfg (assoc-in body ["HostConfig" "Privileged"] true) {"name" "ci-x"})))
    (let [hc (get (gate/ci-rewrite ci-cfg body) "HostConfig")]
      (is (= ["ci-pgdata:/var/lib/postgresql/data"] (get hc "Binds")) "a named volume stays as it was")
      (is (= #{{"Type" "volume" "Source" "nido-c1-code" "Target" "/docker-entrypoint-initdb.d" "ReadOnly" true
                "VolumeOptions" {"Subpath" "brian-worktrees/w1/resources/db"}}
               {"Type" "volume" "Source" "nido-c1-code" "Target" "/out"
                "VolumeOptions" {"Subpath" "brian-worktrees/w1/target"}}}
             (set (get hc "Mounts")))
          "each bind under the checkout is the code volume at the same path below its root"))))

(deftest a-ci-listing-sees-only-ci-containers
  (let [m (gate/ci-list-params {"all" "1" "filters" "{\"label\":[\"x\"]}"} "c1:/w")]
    (is (= "1" (get m "all")))
    (is (= {"label" ["x" "nido-ci.owner=c1:/w"] "name" ["^/ci-"]} (json/parse-string (get m "filters"))))))

(deftest an-upgrade-renames-its-clutchs-containers-through-the-gate
  (is (= {:container "nido-c1-core" :action "rename"} (gate/decide "POST" "/v1.47/containers/nido-c1-core/rename")))
  (is (= {:container "nido-c1-core" :action "stop"} (gate/decide "POST" "/containers/nido-c1-core/stop"))))

;; ── round 1: volumes, networks, execs, queries, and one request a connection ──

(deftest a-volume-is-created-local-with-no-options-and-named-the-clutchs
  (is (= [] (gate/volume-create-refusals clutch-cfg {"Name" "nido-c1-brian-pg-data"})))
  (is (seq (gate/volume-create-refusals clutch-cfg {"Name" "nido-c1-x" "DriverOpts" {"type" "none" "o" "bind" "device" "/"}}))
      "a local volume bound to the host's root is the runtime's socket a mount away")
  (is (seq (gate/volume-create-refusals clutch-cfg {"Name" "nido-c1-x" "Driver" "sshfs"})))
  (is (seq (gate/volume-create-refusals clutch-cfg {"Name" "nido-c2-home"})) "another clutch's name")
  (doseq [v ["nido-c1-signer" "nido-c1-signer-key"] priv [true false]]
    (is (seq (gate/volume-create-refusals (assoc clutch-cfg :privileged? priv) {"Name" v})) "its signer's, whoever asks"))
  (is (seq (gate/volume-create-refusals ci-cfg {"Name" "nido-c1-x"})) "CI names its volumes ci-*")
  (is (= [] (gate/volume-create-refusals ci-cfg {"Name" "ci-pgdata"})))
  (is (seq (gate/volume-create-refusals ci-cfg {"Name" "ci-other"})) "a name the gate read nothing of is no one's"))

(deftest a-container-mounts-only-the-clutchs-own-volumes-with-no-driver-config
  (let [cfg (assoc clutch-cfg :volumes ["nido-machine" "nido-claude" "nido-cache"])]
    (is (= [] (gate/create-refusals cfg (job-create {"Mounts" [{"Type" "volume" "Source" "nido-machine" "Target" "/nido/machine"}]}) {}))
        "the machine-wide volumes the gate is told are the clutch's")
    (is (seq (gate/create-refusals cfg (job-create {"Mounts" [{"Type" "volume" "Source" "nido-c2-secrets" "Target" "/s"}]}) {})))
    (is (seq (gate/create-refusals cfg (job-create {"Binds" ["nido-c2-ctl:/x"]}) {})) "a named Bind is a volume mount too")
    (is (seq (gate/create-refusals cfg (job-create {"Mounts" [{"Type" "volume" "Target" "/x"
                                                               "VolumeOptions" {"DriverConfig" {"Name" "local" "Options" {"device" "/"}}}}]}) {})))
    (is (seq (gate/create-refusals cfg (job-create {"VolumeDriver" "x"}) {})))))

(deftest a-container-joins-only-the-clutchs-networks
  (is (= [] (gate/create-refusals clutch-cfg (job-create {"NetworkMode" "nido-c1"}) {})))
  (is (= [] (gate/create-refusals (assoc clutch-cfg :privileged? true) (job-create {"NetworkMode" "nido-c1-api"}) {}))
      "the core starts its own and intake's on the API network")
  (is (seq (gate/create-refusals clutch-cfg (job-create {"NetworkMode" "nido-c2"}) {})))
  (is (seq (gate/create-refusals clutch-cfg (assoc (job-create) "NetworkingConfig" {"EndpointsConfig" {"nido-c2-api" {}}}) {})))
  (is (seq (gate/create-refusals ci-cfg {"HostConfig" {"NetworkMode" "nido-c1"}} {"name" "ci-x"})) "CI joins none of the clutch's")
  (is (= [] (gate/network-create-refusals clutch-cfg {"Name" "nido-c1-x"})))
  (is (seq (gate/network-create-refusals clutch-cfg {"Name" "nido-c1-x" "Driver" "macvlan"})))
  (is (seq (gate/network-create-refusals ci-cfg {"Name" "nido-c1-x"}))))

(deftest an-exec-is-never-privileged-and-names-no-root-in-the-clutchs-gate
  (is (= [] (gate/exec-refusals clutch-cfg {"Cmd" ["sh"] "User" "1000:1000"})))
  (is (= [] (gate/exec-refusals clutch-cfg {"Cmd" ["sh"]})) "the container's own user")
  (is (= [] (gate/exec-refusals clutch-cfg {"User" "501"})))
  (is (seq (gate/exec-refusals clutch-cfg {"Privileged" true})))
  (doseq [u ["0" "root" "0:0" "root:root" "+0" "-0" "-00:0" "00" ":0" ":" ":20" "toor" "501:0" "0:20" "501:" "501:root" "nobody"
             "501:20:0" " 501" "501\n" "0x0" "4294967296" "501:4294967296" "99999999999999999999"]]
    (is (seq (gate/exec-refusals clutch-cfg {"User" u})) (pr-str u)))
  (testing "root in a CI container keeping the runtime's defaults is not root on the host"
    (is (= [] (gate/exec-refusals ci-cfg {"User" "0"})))
    (is (seq (gate/exec-refusals ci-cfg {"Privileged" true}))))
  (is (= {:exec-create "abc"} (gate/decide "POST" "/v1.47/containers/abc/exec")) "its body is read"))

(deftest a-ci-gate-builds-tags-and-pulls-no-image-of-nidos-and-no-build-runs-on-the-host-network
  (is (seq (gate/query-refusals clutch-cfg "POST" "/v1.47/build" {"networkmode" "host"})))
  (is (= [] (gate/query-refusals (assoc clutch-cfg :privileged? true) "POST" "/v1.47/build" {"t" "nido:abc"}))
      "the upgrade builds nido:<tag>")
  (is (seq (gate/query-refusals ci-cfg "POST" "/v1.47/build" {"t" "nido:abc"})))
  (is (seq (gate/query-refusals ci-cfg "POST" "/v1.47/build" {"t" "docker.io/library/nido-runtime:x"})))
  (is (= [] (gate/query-refusals ci-cfg "POST" "/v1.47/build" {"t" "brian-ci:abc"})))
  (is (seq (gate/query-refusals ci-cfg "POST" "/v1.47/images/brian-ci:abc/tag" {"repo" "nido" "tag" "abc"})))
  (is (seq (gate/query-refusals ci-cfg "POST" "/v1.47/images/create" {"fromImage" "nido" "tag" "abc"}))))

(deftest a-ci-container-carries-no-nido-label-and-unnamed-is-named-by-the-gate
  (is (seq (gate/create-refusals ci-cfg {"Labels" {"nido.clutch" "c1"}} {"name" "ci-x"})))
  (is (= [] (gate/create-refusals ci-cfg {"Image" "brian-ci:1"} {})) "unnamed: the gate names it ci-…")
  (is (seq (gate/create-refusals ci-cfg {"HostConfig" {"Binds" ["nido-c1-machine:/m"]}} {"name" "ci-x"}))
      "no named volume of the clutch's"))

(deftest a-ci-bind-of-the-code-root-itself-is-the-whole-volume
  (let [cfg (assoc ci-cfg :checkout "/nido/code")
        hc (get (gate/ci-rewrite cfg {"HostConfig" {"Binds" ["/nido/code:/src"]}}) "HostConfig")]
    (is (= [{"Type" "volume" "Source" "nido-c1-code" "Target" "/src"}] (get hc "Mounts")))))

(deftest only-what-the-runtime-hijacks-keeps-its-upgrade
  (is (gate/hijack? "POST" "/v1.47/containers/abc/attach"))
  (is (gate/hijack? "POST" "/v1.47/exec/e1/start"))
  (is (gate/hijack? "POST" "/session"))
  (is (not (gate/hijack? "GET" "/v1.47/_ping")))
  (is (not (gate/hijack? "POST" "/v1.47/containers/create"))))

;; ── round 2: host-root knobs, ports, repeated parameters, CI's asker, names, builds ──

(deftest every-knob-that-makes-root-host-root-is-refused-in-both-gates
  ;; `--security-opt systempaths=unconfined` reaches the daemon as emptied MaskedPaths and
  ;; ReadonlyPaths: /proc/sys writable as root is the runtime host's core_pattern
  (doseq [[cfg body q] [[clutch-cfg (job-create) {}]
                        [ci-cfg {"Image" "alpine" "User" "0" "HostConfig" {}} {"name" "ci-x"}]]
          [what hc] [["masked paths" {"MaskedPaths" []}]
                     ["read-only paths" {"ReadonlyPaths" []}]
                     ["masked paths" {"MaskedPaths" ["/proc/kcore"]}]
                     ["security option" {"SecurityOpt" ["seccomp={\"defaultAction\":\"SCMP_ACT_ALLOW\"}"]}]
                     ["security option" {"SecurityOpt" ["apparmor=unconfined"]}]
                     ["security option" {"SecurityOpt" ["apparmor=docker-default-but-mine"]}]
                     ["security option" {"SecurityOpt" ["label=type:spc_t"]}]
                     ["security option" {"SecurityOpt" ["systempaths=unconfined"]}]
                     ["security option" {"SecurityOpt" ["no-new-privileges=false"]}]
                     ["security option" {"SecurityOpt" ["writable-cgroups=true"]}]
                     ["capability set" {"Capabilities" ["CAP_SYS_ADMIN"]}]
                     ["device requests" {"DeviceRequests" [{"Driver" "nvidia"}]}]
                     ["device cgroup rules" {"DeviceCgroupRules" ["a *:* rwm"]}]
                     ["runtime" {"Runtime" "sysbox-runc"}]
                     ["privileged" {"Privileged" true}]
                     ["capabilities" {"CapAdd" ["SYS_ADMIN"]}]
                     ["pid" {"PidMode" "host"}]
                     ["cgroup" {"CgroupnsMode" "host"}]]]
    (let [body (update body "HostConfig" merge hc)
          why (gate/create-refusals cfg body q)]
      (is (some #(str/includes? % what) why) (pr-str [(:mode cfg) hc why]))))
  (testing "root inside a CI container that keeps the defaults passes, and so does no-new-privileges"
    (is (= [] (gate/create-refusals ci-cfg {"Image" "alpine" "User" "0"} {"name" "ci-x"})))
    (is (= [] (gate/create-refusals clutch-cfg (job-create {"SecurityOpt" ["no-new-privileges"]}) {})))
    (is (= [] (gate/create-refusals clutch-cfg (job-create {"Runtime" "runc"}) {})))))

(deftest a-volumes-path-does-not-climb
  (doseq [[cfg body q v] [[clutch-cfg (job-create) {} "nido-c1-code"]
                          [(assoc clutch-cfg :privileged? true) (job-create) {} "nido-c1-code"]
                          [(assoc ci-cfg :owner "c1:/w" :owners {"volumes" {"ci-v" {:exists? true :owner "c1:/w"}}})
                           {"Image" "alpine" "HostConfig" {}} {"name" "ci-x"} "ci-v"]]
          :let [why (fn [sub & [t]] (gate/create-refusals
                                     cfg (assoc-in body ["HostConfig" "Mounts"]
                                                   [{"Type" (or t "volume") "Source" v "Target" "/x" "VolumeOptions" {"Subpath" sub}}]) q))]]
    (doseq [sub [".." "../" "../../nido-c1-secrets/_data" "a/.." "a/../" "a/../.." "a/../b" "/../x" "a//..//b" "./.."]]
      (is (some #(str/includes? % "climbs") (why sub)) (pr-str (:mode cfg) sub)))
    (is (some #(str/includes? % "climbs") (why "../x" "")) "whatever type the mount says it is")
    (doseq [sub ["a" "a/b" "a..b/c" "..." ".ci-tmp/w" ""]]
      (is (not-any? #(str/includes? % "climbs") (why sub)) (pr-str (:mode cfg) sub)))
    (is (= [] (why "a/b")) (str (:mode cfg) ": a plain path passes"))))

(deftest a-port-is-published-only-on-loopback
  (doseq [[cfg body q] [[clutch-cfg (job-create) {}] [ci-cfg {"Image" "alpine" "HostConfig" {}} {"name" "ci-x"}]]]
    (is (= [] (gate/create-refusals (assoc cfg :dashboards #{8800}) (assoc-in body ["HostConfig" "PortBindings"] {"5432/tcp" [{"HostIp" "127.0.0.1" "HostPort" "5432"}]}) q))
        "on 127.0.0.1")
    (doseq [b [[{"HostIp" "" "HostPort" "2222"}] [{"HostIp" "0.0.0.0" "HostPort" "2222"}] [{"HostIp" "::" "HostPort" "2222"}]
               [{"HostPort" "2222"}] [{"HostIp" "127.0.0.1" "HostPort" "1"} {"HostIp" "10.0.0.5" "HostPort" "2"}]]]
      (is (some #(str/includes? % "127.0.0.1") (gate/create-refusals cfg (assoc-in body ["HostConfig" "PortBindings"] {"22/tcp" b}) q))
          (pr-str b)))
    (is (some #(str/includes? % "every exposed port") (gate/create-refusals cfg (assoc-in body ["HostConfig" "PublishAllPorts"] true) q)))))

(deftest ci-publishes-on-no-port-a-dashboard-holds
  (let [why (fn [cfg b] (gate/create-refusals cfg {"Image" "alpine" "HostConfig" {"PortBindings" {"80/tcp" [b]}}} {"name" "ci-x"}))
        cfg (assoc ci-cfg :dashboards #{8800 9200})]
    (doseq [ip ["127.0.0.1" "::1"] port ["8800" "9200" "08800" "8790-8810" "9200-9200"]]
      (is (some #(str/includes? % "dashboard") (why cfg {"HostIp" ip "HostPort" port})) (str ip " " port)))
    (doseq [port ["8801" "" "8801-9199" nil]]
      (is (= [] (why cfg {"HostIp" "127.0.0.1" "HostPort" port})) (pr-str port)))
    (is (seq (why cfg {"HostIp" "127.0.0.1" "HostPort" "8800/tcp"})) "what is no port")
    (is (seq (why ci-cfg {"HostIp" "127.0.0.1" "HostPort" "5432"})) "none, where the dashboards' could not be read")
    (is (= [] (gate/create-refusals (assoc clutch-cfg :privileged? true)
                                    (job-create {"PortBindings" {"8800/tcp" [{"HostIp" "127.0.0.1" "HostPort" "8800"}]}}) {}))
        "the core publishes its clutch's own"))
  (with-gate :ci (fn [line _ _]
                   (if (str/starts-with? line "GET /containers/json?")
                     (json-answer 200 [{"Labels" {"nido.clutch" "c2" "nido.role" "core" "nido.port" "9200"}}
                                       ;; what an image says of a CI container: its clutch and role are emptied
                                       {"Labels" {"nido.clutch" "" "nido.role" "" "nido.port" "5432"}}])
                     (json-answer 201 {})))
    (fn [port _]
      (let [create (fn [p] (ask port (post "/containers/create?name=ci-x"
                                           (json/generate-string {"Image" "alpine" "HostConfig" {"PortBindings" {"80/tcp" [{"HostIp" "::1" "HostPort" p}]}}}))))]
        (is (str/includes? (create "9200") "dashboard holds it") "another clutch's, read of the runtime")
        (is (str/starts-with? (create "5432") "HTTP/1.1 201"))))))

(deftest what-ci-creates-says-nothing-the-gates-or-the-runtime-read
  (doseq [k ["nido.clutch" "nido.role" "nido.port" "nido.anything" "dev.orbstack.domains" "dev.orbstack.http-port" gate/owner-label]
          :let [body {"Labels" {k "x"}} cfg (assoc ci-cfg :owners {"volumes" {"ci-n" {:exists? false}} "networks" {"ci-n" {:exists? false}}})]]
    (is (seq (gate/create-refusals cfg body {"name" "ci-x"})) (str "a container " k))
    (is (seq (gate/volume-create-refusals cfg (assoc body "Name" "ci-n"))) (str "a volume " k))
    (is (seq (gate/network-create-refusals cfg (assoc body "Name" "ci-n"))) (str "a network " k))
    (is (seq (gate/query-refusals ci-cfg "POST" "/v1.47/build" {"t" "ci-x" "labels" (json/generate-string {k "x"})})) (str "a build " k)))
  (let [ok {"com.docker.compose.project" "p" "nidoish" "x"} cfg (assoc ci-cfg :owners {"volumes" {"ci-n" {:exists? false}} "networks" {"ci-n" {:exists? false}}})]
    (is (= [] (gate/create-refusals cfg {"Labels" ok} {"name" "ci-x"})))
    (is (= [] (gate/volume-create-refusals cfg {"Name" "ci-n" "Labels" ok})))
    (is (= [] (gate/network-create-refusals cfg {"Name" "ci-n" "Labels" ok})))
    (is (= [] (gate/query-refusals ci-cfg "POST" "/v1.47/build" {"t" "ci-x" "labels" (json/generate-string ok)}))))
  (testing "the clutch's gate: a network is labelled its own clutch's or none"
    (is (= [] (gate/network-create-refusals clutch-cfg {"Name" "nido-c1-x" "Labels" {"nido.clutch" "c1"}})))
    (is (seq (gate/network-create-refusals clutch-cfg {"Name" "nido-c1-x" "Labels" {"nido.clutch" "c1-x"}})))))

(deftest a-ci-network-makes-no-clutch-of-itself
  ;; a create through the CI gate, then what the clutch's gate makes of its own names
  (let [dir   (java.nio.file.Files/createTempDirectory "gate" (make-array java.nio.file.attribute.FileAttribute 0))
        sock  (str dir "/docker.sock")
        nets  (atom [{"Name" "nido-c1" "Labels" {"nido.clutch" "c1"}}])
        srv   (runtime! sock (atom [])
                        (fn [line _ body]
                          (cond (str/starts-with? line "GET /networks?") (json-answer 200 @nets)
                                (str/starts-with? line "POST /networks/create") (do (swap! nets conj (json/parse-string body)) (json-answer 201 {"Id" "n"}))
                                :else (or (known (if (re-find #"nido-c1-ci" line) :ci :clutch) line) (json-answer 201 {"Id" "x"})))))
        serve (fn [mode] (gate/serve! {:port 0 :bind "127.0.0.1" :socket sock :mode mode :clutch "c1" :code-volume "nido-c1-code"
                                       :code-root "/nido/code"}))
        ci    (serve :ci)
        job   (fn [clutch] (ask (:port clutch) (post "/containers/create" (json/generate-string (job-create {"NetworkMode" "nido-c1-ci"})))))]
    (try
      (is (str/starts-with? (ask (:port ci) (post "/networks/create" (json/generate-string {"Name" "ci-x" "Labels" {"nido.clutch" "c1-ci"}}))) "HTTP/1.1 403"))
      (is (str/starts-with? (ask (:port ci) (post "/networks/create" (json/generate-string {"Name" "ci-y"}))) "HTTP/1.1 201"))
      (let [c (serve :clutch)]
        (try (is (str/starts-with? (job c) "HTTP/1.1 201") "the clutch's Jobs still join its CI network")
             (finally (.close ^java.net.ServerSocket (:server c)))))
      ;; one there all the same, whoever made it, names no clutch: its name does not fit its label
      (swap! nets conj {"Name" "ci-z" "Labels" {"nido.clutch" "c1-ci"}})
      (let [c (serve :clutch)]
        (try (is (str/starts-with? (job c) "HTTP/1.1 201"))
             (finally (.close ^java.net.ServerSocket (:server c)))))
      ;; a clutch truly there is one
      (swap! nets conj {"Name" "nido-c1-ci-api" "Labels" {"nido.clutch" "c1-ci"}})
      (let [c (serve :clutch)]
        (try (is (str/starts-with? (job c) "HTTP/1.1 403"))
             (finally (.close ^java.net.ServerSocket (:server c)))))
      (finally (.close ^java.net.ServerSocket (:server ci)) (.close srv)))))

(deftest a-gate-that-cannot-learn-the-clutches-refuses
  (let [dir  (java.nio.file.Files/createTempDirectory "gate" (make-array java.nio.file.attribute.FileAttribute 0))
        sock (str dir "/docker.sock")
        down (atom true)
        srv  (runtime! sock (atom []) (fn [line _ _]
                                        (if (and @down (str/starts-with? line "GET /networks?"))
                                          (json-answer 500 {"message" "busy"})
                                          (or (known :clutch line) (json-answer 201 {"Id" "x"})))))
        {:keys [port server]} (gate/serve! {:port 0 :bind "127.0.0.1" :socket sock :mode :clutch :clutch "c1"})
        vol  (post "/volumes/create" (json/generate-string {"Name" "nido-c1-b-secrets"}))]
    (try
      (is (str/includes? (ask port vol) "which clutches it holds"))
      (reset! down false)
      (is (str/starts-with? (ask port vol) "HTTP/1.1 201") "asked again at once, never a kept no-answer")
      (finally (.close ^java.net.ServerSocket server) (.close srv)))))

(deftest a-containers-role-is-what-its-creator-said-never-its-images
  (is (= "" (get-in (gate/without-image-roles (assoc clutch-cfg :privileged? true) (job-create)) ["Labels" "nido.role"]))
      "a Job the core starts from a session's image")
  (is (= "core" (get-in (gate/without-image-roles (assoc clutch-cfg :privileged? true) (job-create nil {"nido.role" "core"})) ["Labels" "nido.role"])))
  (testing "and the short containers of a bring-up, which hold the secrets, are the core's to act on alone"
    (doseq [role ["volume-init" "keep-check" "register" "copy-in" "import-home"]
            :let [i {"Name" "/x" "Config" {"Labels" {"nido.clutch" "c1" "nido.role" role}}}]]
      (is (seq (gate/act-refusals (assoc clutch-cfg :privileged? false) i "exec" {})) role)
      (is (= [] (gate/act-refusals (assoc clutch-cfg :privileged? true) i "exec" {})) role))))

(defn- labels-in-source
  "Every label of nido's own a source file of nido's says in a string: `nido.x` at the string's start,
   after label= or inside a format's Label, but the names of its namespaces."
  []
  (let [files (filter #(str/ends-with? (str %) ".clj") (mapcat #(file-seq (java.io.File. ^String %)) ["src/nido" "src/tasks"]))
        text  (mapv slurp files)
        nss   (set (keep #(second (re-find #"\(ns (?:\^\S+ )?([a-z0-9.-]+)" %)) text))
        ;; an image's labels, a namespace of the host's config or a script's, a file: no container's
        other #{"nido.build" "nido.base" "nido.host.enclosure.driver" "nido.proto.readings.guard" "nido.proto.readings.core-host" "nido.iconset"}]
    (into (sorted-set)
          (comp (mapcat #(map second (re-seq #"(?:\"|label=|Label \\\")(nido\.[a-zA-Z_.-]*[a-zA-Z_])(?=[\"=\\\s])" %)))
                (remove nss) (remove other))
          text)))

(deftest every-label-nido-says-is-one-an-image-cannot-say
  ;; round 12 decision 1: the labels emptied are read from the place the readers use, and a new one fails here
  (let [said (labels-in-source)]
    (is (every? said ["nido.clutch" "nido.role" "nido.session" "nido.chat.role" "nido.service" "nido.verb"]) "the reading finds them")
    (is (= #{} (set (remove (set gate/nido-labels) said))))))

(deftest an-images-labels-reach-no-container-a-gate-creates
  ;; round 12 decisions 1 and 2
  (let [forged {"nido.session" "brian/other" "nido.core.NIDO_CORE_WS" "ws-x" "nido.chat.role" "operator" "nido.token-sha" "ab"
                "nido.enclosure" "nido-ctr-aaaaaaaaaaaaaaaa" "nido.new" "x" "dev.orbstack.domains" "a.local" "com.example" "kept"}
        made (fn [mode labels body image]
               (with-gate mode
                 (fn [line _ _] (if (str/starts-with? line "GET /images/")
                                  image
                                  (json-answer 201 {"Id" "x"})))
                 (fn [port seen]
                   (let [a (ask port (post (str "/containers/create" (when (= :ci mode) "?name=ci-x")) (json/generate-string (assoc body "Labels" labels))))]
                     {:answer a :body (some-> (filter #(str/starts-with? (:line %) "POST /containers/create") (seen)) last :body json/parse-string)}))))
        image (json-answer 200 {"Id" "sha256:x" "Config" {"Labels" forged}})]
    (doseq [[mode labels body] [[:ci {} {"Image" "ci-img:1"}]
                                [:clutch {"nido.clutch" "c1"} {"Image" (str "sha256:" (apply str (repeat 64 "a")))}]]
            :let [ls (get-in (made mode labels body image) [:body "Labels"])]]
      (doseq [k (keys (dissoc forged "com.example"))] (is (= "" (get ls k)) (str mode " " k)))
      (is (not (contains? ls "com.example")) "what is nobody's to read is left"))
    (testing "what nido says itself stays, and a container with no Enclosure is not given an empty one"
      (let [ls (get-in (made :clutch {"nido.clutch" "c1" "nido.session" "p/s"} {"Image" "alpine"} (json-answer 404 {"message" "no such image"})) [:body "Labels"])]
        (is (= ["c1" "p/s" ""] (map ls ["nido.clutch" "nido.session" "nido.chat.role"])))
        (is (not (contains? ls "nido.enclosure")))))
    (testing "an image the runtime does not answer for makes nothing"
      (let [{:keys [answer body]} (made :ci {} {"Image" "ci-img:1"} (json-answer 500 {"message" "busy"}))]
        (is (str/starts-with? answer "HTTP/1.1 403")) (is (nil? body))))))

(deftest a-mounts-volume-is-labelled-as-one-ci-creates
  ;; round 12 decision 3
  (let [body (fn [labels] {"Image" "alpine" "HostConfig" {"Mounts" [{"Type" "volume" "Target" "/d" "VolumeOptions" {"Labels" labels}}]}})]
    (is (= [] (gate/create-refusals ci-cfg (body {"com.example" "x"}) {"name" "ci-x"})))
    (doseq [k ["nido.clutch" "dev.orbstack.domains" gate/owner-label gate/maker-label]]
      (is (seq (gate/create-refusals ci-cfg (body {k "x"}) {"name" "ci-x"})) k))
    (is (seq (gate/create-refusals clutch-cfg (assoc-in (job-create) ["HostConfig" "Mounts"] (get-in (body {gate/owner-label "x"}) ["HostConfig" "Mounts"])) {})))))

(deftest a-containers-labels-make-it-something-only-under-the-name-nido-gives-that
  (let [job "nido-ctr-0123456789abcdef" chat "nido-c1-chat-0123456789abcdef"
        ls (fn [& kvs] (reduce (fn [m [k v]] (assoc m k v)) {"nido.clutch" "c1"} (partition 2 kvs)))]
    (is (gate/fits-name? "c1" job (ls "nido.enclosure" job)))
    (is (gate/fits-name? "c1" chat (ls "nido.role" "chat")))
    (is (gate/fits-name? "c1" "nido-c1-brian-pg" (ls "nido.role" "service" "nido.service" "brian/pg")))
    (doseq [[n s] [["adoring_turing" "brian/pg"] ["nido-c1-brian-db" "brian/pg"] ["nido-c1-brian-pg" ""] ["nido-c1-core" "core/"]]]
      (is (not (gate/fits-name? "c1" n (ls "nido.role" "service" "nido.service" s))) (pr-str n s)))
    (doseq [id ["land-0123456789ab" "prep-0123456789ab" "20261227-101010-0a1b2c" "20261227-101010-123-0a1b2c"], r ["make" "data"]]
      (is (gate/fits-name? "c1" (str "nido-c1-" r "-" id) (ls "nido.role" r)) id))
    (is (gate/fits-name? "c1" "nido-c1-data-import" (ls "nido.role" "data")) "what a cutover's import runs")
    (doseq [[n r] [["nido-c1-make-import" "make"] ["nido-c1-make-x" "make"] ["nido-c1-data-land-0123456789ab" "make"]]]
      (is (not (gate/fits-name? "c1" n (ls "nido.role" r))) n))
    (is (gate/fits-name? "c1" "nido-c1-brian-feat" (ls "nido.role" "session" "nido.session" "brian/feat")))
    (doseq [[n l] [["adoring_turing" (ls "nido.role" "chat" "nido.chat.role" "operator")]
                   ["adoring_turing" (ls "nido.enclosure" job)] ["ci-x" (ls "nido.role" "session" "nido.session" "brian/feat")]
                   [job (ls "nido.enclosure" "nido-ctr-aaaaaaaaaaaaaaaa")] [job (ls)]
                   [job (ls "nido.enclosure" job "nido.role" "chat")] ["nido-c1-brian-feat" (ls "nido.role" "chat")]
                   [chat (ls "nido.role" "session" "nido.session" "chat/0123456789abcdef")]
                   ["nido-c1-fukan-feat" (ls "nido.role" "session" "nido.session" "brian/feat")]
                   [chat (ls "nido.role" "chat" "nido.clutch" "c2")] [nil nil]]]
      (is (not (gate/fits-name? "c1" n l)) (pr-str n l)))))

(deftest ci-names-no-image-of-nidos-however-it-is-spelled
  (doseq [r ["nido" "nido:abc" "NIDO:abc" "docker.io/library/nido:abc" "localhost:5000/nido:x"
             "nido:x@sha256:0123" "nido@sha256:0123" "registry.example.com:443/team/nido-runtime:1" "Nido-Runtime"]]
    (is (gate/nido-ref? r) r)
    (is (seq (gate/query-refusals ci-cfg "POST" "/v1.47/build" {"t" r})) r)
    (is (seq (gate/query-refusals ci-cfg "POST" "/v1.47/images/create" {"fromImage" r})) r)
    (is (seq (gate/query-refusals ci-cfg "POST" "/v1.47/images/abc/tag" {"repo" r})) r))
  (doseq [r ["brian-ci:abc" "localhost:5000/brian:nido" "nidobuild/x" "postgres:17"]]
    (is (= [] (gate/query-refusals ci-cfg "POST" "/v1.47/build" {"t" r})) r))
  (is (seq (gate/query-refusals clutch-cfg "POST" "/v1.47/build" {"networkmode" "container:nido-c1-core"}))
      "nor on another container's network"))

(deftest ci-buildkit-passes-only-where-the-builder-refuses-the-host-network
  (doseq [p ["/session" "/grpc" "/v1.47/session"]]
    (is (seq (gate/query-refusals ci-cfg "POST" p {})) "the builder's setting unread")
    (is (seq (gate/query-refusals (assoc ci-cfg :builder :allowed) "POST" p {})))
    (is (seq (gate/query-refusals (assoc ci-cfg :builder :unknown) "POST" p {})))
    (is (= [] (gate/query-refusals (assoc ci-cfg :builder :refused) "POST" p {}))))
  (is (= [] (gate/query-refusals clutch-cfg "POST" "/grpc" {})) "nido's own builds go through its gate")
  (is (= :refused (gate/entitlement-of 1 "ERROR: failed to solve: granting entitlement network.host is not allowed by build daemon configuration")))
  (is (= :allowed (gate/entitlement-of 1 "runc run failed: exec: \"/bin/sh\": stat /bin/sh: no such file or directory")))
  (is (= :allowed (gate/entitlement-of 0 "")))
  (is (= :unknown (gate/entitlement-of 1 "Cannot connect to the Docker daemon")))
  (is (= :unknown (gate/entitlement-of 1 "unknown entitlement network.host")) "only the builder's own refusal is one"))

(deftest the-builder-is-asked-through-buildx-and-every-doubt-is-unknown
  (let [asked (atom nil)
        ask (fn [answer] (gate/builder-entitlement (fn [argv opts] (reset! asked [argv opts]) answer) "/run/x.sock"))]
    (is (= {:says :refused :line "ERROR: granting entitlement network.host is not allowed by build daemon configuration"}
           (ask {:exit 1 :out "#1 building\nERROR: granting entitlement network.host is not allowed by build daemon configuration\n\n" :err ""}))
        "with the client's last line")
    (let [[argv {:keys [timeout-ms in env err]}] @asked]
      (is (= ["docker" "-H" "unix:///run/x.sock" "buildx" "build" "--network" "host" "--no-cache" "-"] argv)
          "a fixed argv naming buildx, which never falls back to the classic builder")
      (is (= "FROM scratch\nRUN true\n" in))
      (is (= :out err) "what the client says of a refusal, it says on stderr")
      (is (<= timeout-ms 60000) "bounded")
      (is (every? #(and (contains? env %) (nil? (get env %))) ["DOCKER_HOST" "DOCKER_CONTEXT" "BUILDX_BUILDER" "BUILDKIT_HOST"])
          "nothing of this process's environment chooses another daemon"))
    (is (= :allowed (:says (ask {:exit 1 :out "exec: \"/bin/sh\": no such file" :err ""}))))
    (is (= {:says :unknown :line "docker: unknown command: docker buildx"}
           (ask {:exit 1 :out "docker: unknown command: docker buildx\n" :err ""})))
    (is (= {:says :unknown :line nil} (ask {:exit 1 :out "" :err ""})) "a client that says nothing")
    (is (= :unknown (:says (ask {:timed-out true}))) "a daemon that never answers")
    (is (= {:says :unknown :line "no docker here"} (ask {:not-started true :message "no docker here"})))
    (is (= :unknown (:says (gate/builder-entitlement (fn [_ _] (throw (ex-info "x" {}))) "/run/x.sock"))))))

(deftest the-gate-logs-its-first-reading-of-the-builder-whatever-it-is
  (doseq [[says words] {:unknown "could not be asked" :allowed "BuildKit is refused to CI until the daemon refuses it" :refused "BuildKit passed to CI"}]
    (let [line (#'gate/builder-words {:says says :line "the client's words"})]
      (is (str/starts-with? line (str "nido gate: builder network-host " (name says))))
      (is (str/includes? line words))
      (is (= (not= :refused says) (str/includes? line "the client's words")))))
  (let [said (atom [])
        served (with-redefs [gate/builder-entitlement (fn [_ _] {:says :unknown :line "no plugin"})
                             gate/builder-words (fn [v] (swap! said conj v) "")]
                 (let [s (gate/serve! {:mode :ci :clutch "c1" :port 0 :bind "127.0.0.1" :socket "/none.sock" :call (fn [_ _])})]
                   (loop [n 400] (when (and (pos? n) (empty? @said)) (Thread/sleep 25) (recur (dec n))))
                   s))]
    (.close ^java.net.ServerSocket (:server served))
    (is (= [{:says :unknown :line "no plugin"}] @said) "an unknown builder is logged, not silent")))

(deftest a-clutchs-names-are-never-a-longer-clutchs
  (let [a {:mode :clutch :clutch "a" :others ["a" "a-b"] :volumes ["nido-machine"]}]
    (is (gate/own-network? a "nido-a"))
    (is (gate/own-network? a "nido-a-api"))
    (is (not (gate/own-network? a "nido-a-b")) "clutch a-b's network")
    (is (not (gate/own-network? a "nido-a-b-ci")))
    (is (not (gate/own-volume? a "nido-a-b-secrets")) "clutch a-b's secrets")
    (is (gate/own-volume? a "nido-a-brian-pg-data") "a's own, whose next word only begins with b")
    (is (seq (gate/create-refusals a (job-create {"Mounts" [{"Type" "volume" "Source" "nido-a-b-ctl" "Target" "/x"}]} {"nido.clutch" "a"}) {})))
    (is (seq (gate/volume-create-refusals a {"Name" "nido-a-b-code"})))
    (is (seq (gate/network-create-refusals a {"Name" "nido-a-b-x"}))))
  (is (gate/own-network? {:mode :clutch :clutch "a-b" :others ["a" "a-b"]} "nido-a-b-ci") "a-b's own"))

(deftest a-ci-gate-knows-its-asker-and-scopes-everything-to-it
  (let [cfg {:clutch "c1" :code-root "/nido/code"}
        session {"Config" {"WorkingDir" "/nido/code/brian-worktrees/b1" "Labels" {"nido.clutch" "c1" "nido.role" "session"}}}]
    (is (= {:root "/nido/code/brian-worktrees/b1" :owner "c1:/nido/code/brian-worktrees/b1"} (gate/asker-scope cfg session)))
    (is (nil? (gate/asker-scope cfg (assoc-in session ["Config" "Labels" "nido.clutch"] "c2"))) "another clutch's")
    (is (nil? (gate/asker-scope cfg (assoc-in session ["Config" "WorkingDir"] "/nido/code"))) "the whole code volume is no worktree")
    (is (nil? (gate/asker-scope cfg (assoc-in session ["Config" "WorkingDir"] "/nido/code/.ci-tmp/x"))))
    (is (nil? (gate/asker-scope cfg (assoc-in session ["Config" "WorkingDir"] "/nido/machine/homes/c1"))))
    (is (nil? (gate/asker-scope cfg (assoc-in session ["Config" "WorkingDir"] "/nido/code/../machine"))))
    (is (nil? (gate/asker-scope cfg nil))))
  (is (= "/nido/code/.ci-tmp/brian-worktrees_-b1" (gate/ci-tmpdir "/nido/code" "/nido/code/brian-worktrees/b1")))
  (testing "no two worktrees are given one temporary directory"
    (let [roots (map #(str "/nido/code/" %) ["a/b" "a--b" "a_-b" "a__b" "a_/b" "a/_b" "a/-b" "a-/b" "a/b/c" "a/b--c" "a--b/c" "a_b" "a__-b"])]
      (is (= (count roots) (count (set (map #(gate/ci-tmpdir "/nido/code" %) roots)))))
      (is (every? #(re-matches #"/nido/code/\.ci-tmp/[^/]+" (gate/ci-tmpdir "/nido/code" %)) roots))))
  (testing "binds only under the asker's worktree and its temporary directory"
    (let [c (fn [src] (gate/create-refusals ci-cfg {"HostConfig" {"Binds" [(str src ":/x")]}} {"name" "ci-x"}))]
      (is (= [] (c "/nido/code/brian-worktrees/w1/resources")))
      (is (= [] (c "/nido/code/.ci-tmp/brian-worktrees_-w1/tmp.abc")))
      (doseq [src ["/nido/code" "/nido/code/nido" "/nido/code/brian" "/nido/code/brian-worktrees/w2"
                   "/nido/code/brian-worktrees/w10" "/nido/code/.ci-tmp/brian-worktrees_-w2/x" "/nido/code/.ci-tmp"]]
        (is (seq (c src)) src))))
  (testing "an asker it cannot name gets nothing"
    (is (seq (gate/create-refusals (dissoc ci-cfg :root :owner) {"Image" "alpine"} {"name" "ci-x"}))))
  (testing "no caller sets the owner label"
    (is (seq (gate/create-refusals ci-cfg {"Labels" {gate/owner-label "c1:/nido/code/brian-worktrees/w2"}} {"name" "ci-x"})))
    (is (seq (gate/volume-create-refusals ci-cfg {"Name" "ci-pgdata" "Labels" {gate/owner-label "x"}})))
    (is (seq (gate/network-create-refusals (assoc ci-cfg :owners {"volumes" {"ci-n" {:exists? false}} "networks" {"ci-n" {:exists? false}}}) {"Name" "ci-n" "Labels" {gate/owner-label "x"}}))))
  (testing "volumes and networks are the asker's, or new"
    (let [read {"ci-mine" {:exists? true :owner (:owner ci-cfg)}
                "ci-theirs" {:exists? true :owner "c1:/nido/code/brian-worktrees/w2"}
                "ci-unlabelled" {:exists? true :owner nil}
                "ci-new" {:exists? false}}
          cfg (assoc ci-cfg :owners {"volumes" read "networks" read})]
      (is (gate/own-volume? cfg "ci-mine"))
      (is (gate/own-volume? cfg "ci-new"))
      (is (not (gate/own-volume? cfg "ci-theirs")))
      (is (not (gate/own-volume? cfg "ci-unlabelled")))
      (is (gate/own-network? cfg "ci-mine"))
      (is (not (gate/own-network? cfg "ci-theirs")))
      (is (seq (gate/create-refusals cfg {"HostConfig" {"Binds" ["ci-theirs:/d"]}} {"name" "ci-x"})))
      (is (seq (gate/create-refusals cfg {"HostConfig" {"NetworkMode" "ci-theirs"}} {"name" "ci-x"})))
      (is (= [] (gate/create-refusals cfg {"HostConfig" {"NetworkMode" "ci-mine"}} {"name" "ci-x"})))))
  (testing "compose's network_mode: service:<x> joins only the asker's own container"
    (is (= [] (gate/create-refusals (assoc ci-cfg :joinable ["abc123"]) {"HostConfig" {"NetworkMode" "container:abc123"}} {"name" "ci-x"})))
    (is (seq (gate/create-refusals ci-cfg {"HostConfig" {"NetworkMode" "container:abc123"}} {"name" "ci-x"})))
    (is (seq (gate/create-refusals clutch-cfg (job-create {"NetworkMode" "container:abc123"}) {})) "never in the clutch's gate")))

;; ── over the wire: what reaches the runtime, byte for byte ───────────────────

(defn- read-until-blank [^java.io.InputStream in]
  (let [b (java.io.ByteArrayOutputStream.)]
    (loop []
      (let [c (.read in)]
        (when-not (neg? c)
          (.write b c)
          (when-not (str/ends-with? (.toString b "ISO-8859-1") "\r\n\r\n") (recur)))))
    (.toString b "ISO-8859-1")))

(defn- runtime!
  "A stand-in for the runtime on a Unix socket at `path`. It reads each connection's first request —
   head, and the body its framing declares — answers the bytes `(answer request-line head body)`
   gives, as a string, and then reads on for 400 ms, as the runtime does on a connection it keeps
   open. Each connection is kept in `seen` as {:line :head :body :after}, :after what came behind."
  [path seen answer]
  (let [srv (doto (java.nio.channels.ServerSocketChannel/open java.net.StandardProtocolFamily/UNIX)
              (.bind (java.net.UnixDomainSocketAddress/of (str path))))]
    (future
      (try
        (loop []
          (let [ch (.accept srv)]
            (future
              (try
                (with-open [ch ch]
                  (let [in   (java.nio.channels.Channels/newInputStream ch)
                        out  (java.nio.channels.Channels/newOutputStream ch)
                        head (read-until-blank in)
                        line (first (str/split-lines head))
                        body (cond
                               (re-find #"(?i)transfer-encoding: chunked" head)
                               (let [b (java.io.ByteArrayOutputStream.)]
                                 (loop [] (let [c (.read in)]
                                            (when-not (neg? c)
                                              (.write b c)
                                              (when-not (str/ends-with? (.toString b "ISO-8859-1") "0\r\n\r\n") (recur)))))
                                 (.toString b "ISO-8859-1"))
                               :else (let [n (some-> (re-find #"(?i)content-length: (\d+)" head) second parse-long)]
                                       (String. (.readNBytes in (int (or n 0))) "ISO-8859-1")))
                        after (java.io.ByteArrayOutputStream.)
                        entry (atom nil)]
                    (.write out (.getBytes ^String (answer line head body) "ISO-8859-1"))
                    (.flush out)
                    (let [r (future (try (loop [] (let [c (.read in)] (when-not (neg? c) (.write after c) (recur))))
                                         (catch Exception _ nil)))]
                      (deref r 400 nil)
                      (reset! entry {:line line :head head :body body :after (.toString after "ISO-8859-1")})
                      (swap! seen conj @entry))))
                (catch Exception _ nil)))
            (recur)))
        (catch Exception _ nil)))
    srv))

(defn- json-answer [status body]
  (let [b (json/generate-string body)]
    (str "HTTP/1.1 " status " X\r\nContent-Type: application/json\r\nContent-Length: " (count b) "\r\n\r\n" b)))

(def ^:private asker-id (apply str (repeat 64 "a")))
(def ^:private mine-id (apply str (repeat 64 "b")))

(defn- known
  "What the runtime says of who asks the gate of `mode`, and of the asker's own container `mine`, its
   exec e1 and its network ci-net; nil for any other line."
  [mode line]
  (let [ci? (= :ci mode)]
    (cond
      (str/starts-with? line "GET /networks?") (json-answer 200 [{"Name" "nido-c1" "Labels" {"nido.clutch" "c1"}}])
      (re-find #"^GET /networks/nido-c1-(api|ci) " line)
      (json-answer 200 {"Containers" {asker-id {"IPv4Address" "127.0.0.1/16"}}})
      (str/includes? line (str "GET /containers/" asker-id "/json"))
      (json-answer 200 {"Id" asker-id "Name" "/nido-c1-verb-x"
                        "Config" {"WorkingDir" "/nido/code/w1" "User" "501:20" "Labels" {"nido.clutch" "c1" "nido.role" (if ci? "session" "verb")}}})
      (or (str/starts-with? line "GET /containers/mine/json") (str/starts-with? line (str "GET /containers/" mine-id "/json")))
      (json-answer 200 {"Id" mine-id "Name" (if ci? "/ci-mine" "/nido-ctr-0123456789abcdef")
                        "Config" {"Labels" (if ci? {gate/owner-label "c1:/nido/code/w1"} {"nido.clutch" "c1"})}})
      (str/starts-with? line "GET /containers/other/json")
      (json-answer 200 {"Id" "cc" "Name" "/other" "Config" {"Labels" {"nido.clutch" "c2"}}})
      (str/starts-with? line "GET /containers/gone/json") (json-answer 404 {"message" "No such container: gone"})
      (re-find #"^GET /images/(alpine|nido:abc)/json " line) (json-answer 404 {"message" "no such image"})
      (str/starts-with? line "GET /exec/e1/json") (json-answer 200 {"ContainerID" mine-id})
      (str/starts-with? line "GET /volumes/") (json-answer 404 {"message" "no such volume"})
      (str/starts-with? line "GET /networks/ci-net") (json-answer 200 {"Name" "ci-net" "Id" "dd" "Labels" {gate/owner-label "c1:/nido/code/w1"}})
      (str/starts-with? line "GET /networks/") (json-answer 404 {"message" "no such network"}))))

(defn- own-read?
  "Whether a request the runtime saw is one the gate asks for itself."
  [mode {:keys [line]}]
  (boolean (and (str/starts-with? line "GET ") (known mode line))))

(defn- with-gate
  "Run `(f port seen)` against a gate of `mode` before a stand-in runtime that answers `(answer line
   head body)` to what the gate passes; `seen` answers the requests it passed."
  [mode answer f]
  (let [dir  (java.nio.file.Files/createTempDirectory "gate" (make-array java.nio.file.attribute.FileAttribute 0))
        sock (str dir "/docker.sock")
        seen (atom [])
        srv  (runtime! sock seen (fn [line head body] (or (known mode line) (answer line head body))))
        {:keys [server port builder]}
        (gate/serve! {:port 0 :bind "127.0.0.1" :socket sock :mode mode :clutch "c1" :code-volume "nido-c1-code"
                      :code-root "/nido/code"})]
    (reset! builder :refused)
    (try (f port (fn [] (Thread/sleep 600) (vec (remove #(own-read? mode %) @seen))))
         (finally (.close ^java.net.ServerSocket server) (.close srv)))))

(defn- ask
  "Everything a gate at `port` answers to the bytes `raw`."
  [port ^String raw]
  (with-open [c (java.net.Socket. "127.0.0.1" (int port))]
    (.setSoTimeout c 8000)
    (let [o (.getOutputStream c)]
      (.write o (.getBytes raw "ISO-8859-1")) (.flush o)
      (try (slurp (.getInputStream c) :encoding "ISO-8859-1")
           (catch java.net.SocketException e (str "RESET " (ex-message e)))
           (catch java.net.SocketTimeoutException _ "TIMEOUT")))))

(defn- post
  "A POST of `path` with JSON text `body`, and `headers` (each ending CRLF)."
  [path body & [headers]]
  (str "POST " path " HTTP/1.1\r\nHost: d\r\n" headers
       (when body (str "Content-Type: application/json\r\nContent-Length: " (count body) "\r\n")) "\r\n" body))

(def ^:private smuggled (post "/containers/create" "{\"HostConfig\":{\"Privileged\":true}}"))

(deftest nothing-a-client-writes-after-its-request-reaches-the-runtime-unless-the-runtime-takes-over
  (let [upgrade "Connection: Upgrade\r\nUpgrade: tcp\r\n"
        plain-answers {"an empty 200, as a detached start's" "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n"
                       "a refusal" (json-answer 400 {"message" "protocol x not supported"})
                       "a conflict" (json-answer 409 {"message" "it is paused"})
                       "chunks" "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.docker.raw-stream\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nok\r\n0\r\n\r\n"
                       "a stream's type with a length" "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.docker.raw-stream\r\nContent-Length: 2\r\n\r\nok"
                       "a server's error" (json-answer 500 {"message" "x"})}]
    (doseq [mode [:ci :clutch]
            [what req] {"attach" (post "/containers/mine/attach?stream=1" nil upgrade)
                        "exec start, detached, asking to upgrade" (post "/exec/e1/start" "{\"Detach\":true}" upgrade)
                        "exec start" (post "/v1.47/exec/e1/start" "{\"Detach\":false}" upgrade)
                        "session" (post "/session" nil "Connection: Upgrade\r\nUpgrade: x\r\n")
                        "grpc" (post "/grpc" nil "Connection: Upgrade\r\nUpgrade: h2c\r\n")
                        "a plain request" (post "/images/create?fromImage=alpine" nil)
                        "a build" "POST /build HTTP/1.1\r\nHost: d\r\nContent-Type: application/x-tar\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nab\r\n0\r\n\r\n"}]
      (with-gate mode (fn [line _ _] (get plain-answers (second (re-find #"answer=(.*)" line)) (json-answer 400 {"message" "no"})))
        (fn [port seen]
          (let [r (ask port (str req smuggled)) s (seen)]
            (is (str/starts-with? r "HTTP/1.1 400") (pr-str mode what r))
            (is (= 1 (count s)) (pr-str mode what (map :line s)))
            (is (= "" (:after (first s))) (str mode " " what ": smuggled past the gate"))))))
    (doseq [[what answer] plain-answers mode [:ci :clutch]]
      (with-gate mode (constantly answer)
        (fn [port seen]
          (let [r (ask port (str (post "/exec/e1/start" "{\"Detach\":true}" upgrade) smuggled)) s (seen)]
            (is (str/starts-with? r (subs answer 0 12)) (str what ": the answer is passed back: " r))
            (is (str/includes? r "Connection: close") what)
            (is (= [""] (map :after s)) (str mode ", answered " what ": smuggled past the gate"))))))
    (testing "a log's answer is of a raw stream's type and takes nothing over"
      (with-gate :clutch (constantly (get plain-answers "chunks"))
        (fn [port seen]
          (let [r (ask port (str "GET /containers/mine/logs?follow=1&stdout=1 HTTP/1.1\r\nHost: d\r\nConnection: Upgrade\r\nUpgrade: tcp\r\n\r\n" smuggled))]
            (is (str/ends-with? r "2\r\nok\r\n0\r\n\r\n") r)
            (is (= [""] (map :after (seen))))
            (is (not (re-find #"(?i)upgrade" (:head (first (seen))))) "and no Upgrade is passed where none can be")))))))

(deftest a-connection-the-runtime-takes-over-streams-both-ways
  (doseq [[what answer] {"101" "HTTP/1.1 101 UPGRADED\r\nContent-Type: application/vnd.docker.raw-stream\r\nConnection: Upgrade\r\nUpgrade: tcp\r\n\r\nout"
                         "raw 200" "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.docker.raw-stream\r\n\r\nout"
                         "multiplexed 200" "HTTP/1.1 200 OK\r\nContent-Type: application/vnd.docker.multiplexed-stream\r\n\r\nout"}]
    (with-gate :clutch (constantly answer)
      (fn [port seen]
        (let [r (ask port (str (post "/exec/e1/start" "{\"Tty\":false}" "Connection: Upgrade\r\nUpgrade: tcp\r\n") "stdin, sent early"))]
          (is (= r answer) what)
          (is (= ["stdin, sent early"] (map :after (seen))) (str what ": held until the runtime's answer, then passed")))))))

(deftest a-body-is-read-letter-for-letter-and-sent-on-in-the-gates-own-words
  (let [ok (constantly (json-answer 201 {"Id" "x"}))
        clutch-labels "\"Labels\":{\"nido.clutch\":\"c1\"}"]
    (doseq [[mode path body says]
            (concat
             (for [mode [:ci :clutch]
                   [body says] [["{\"HostConfig\":{\"privileged\":true}}" "no key \"HostConfig.privileged\""]
                                ["{\"hostconfig\":{\"Privileged\":true,\"Binds\":[\"/:/h\"]}}" "no key \"hostconfig\""]
                                ["{\"HostConfig\":{\"Privileged\":true},\"HostConfig\":{}}" "repeats its key HostConfig"]
                                ["{\"HostConfig\":{\"Privileged\":true,\"Privileged\":false}}" "repeats its key Privileged"]
                                ["{\"HostConfig\":{\"Privileged\":true,\"\\u0050rivileged\":false}}" "repeats its key Privileged"]
                                ["{\"HostConfig\":{\"Privileged\":\"true\"}}" "HostConfig.Privileged is not true or false"]
                                ["{\"NetworkingConfig\":{\"EndpointsConfig\":{\"bridge\":{\"NetworkID\":\"0123\"}}}}" "NetworkID is refused"]
                                ["{\"HostConfig\":{\"LogConfig\":{\"Type\":\"syslog\"}}}" "LogConfig.Type is not one of"]
                                ["{\"HostConfig\":{\"Mounts\":[{\"Type\":\"volume\",\"volumeoptions\":{}}]}}" "volumeoptions"]
                                ["{} {}" "not one JSON value"]
                                ["[]" "no JSON object"]]]
               [mode "/containers/create" body says])
             [[:ci "/containers/mine/exec" "{\"privileged\":true,\"user\":\"0\"}" "no key \"privileged\""]
              [:clutch "/containers/mine/exec" "{\"user\":\"0\"}" "no key \"user\""]
              [:ci "/volumes/create" "{\"Name\":\"ci-v\",\"driveropts\":{\"device\":\"/\"}}" "no key \"driveropts\""]
              [:clutch "/networks/create" "{\"Name\":\"nido-c1-x\",\"options\":{}}" "no key \"options\""]
              [:ci "/networks/ci-net/connect" "{\"Container\":\"mine\",\"container\":\"other\"}" "no key \"container\""]])]
      (with-gate mode ok
        (fn [port seen]
          (let [r (ask port (post path body))]
            (is (str/starts-with? r "HTTP/1.1 403") (pr-str mode path body r))
            (is (str/includes? (str (get (json/parse-string (second (str/split r #"\r\n\r\n" 2))) "message")) says) (pr-str mode body r))
            (is (= [] (seen)) "the runtime saw nothing")))))
    (doseq [mode [:ci :clutch]]
      (with-gate mode ok
        (fn [port seen]
          (is (str/starts-with? (ask port (post "/v1.47/containers/create?name=" (str "{ \"Image\" : \"alpine\", " clutch-labels ", \"HostConfig\":{} }")))
                                (if (= :ci mode) "HTTP/1.1 403" "HTTP/1.1 201")) "CI gives no nido label")
          (ask port (post "/v1.47/containers/create" (if (= :ci mode) "{ \"Image\" : \"alpine\" }" (str "{ \"Image\" : \"alpine\", " clutch-labels " }"))))
          (let [{:keys [body line]} (last (seen)) sent (json/parse-string body)]
            (is (not (str/includes? body "\" :")) "in the gate's encoding, not the caller's")
            (is (= "alpine" (get sent "Image")))
            (is (= "" (get-in sent ["Labels" "nido.role"])) "an image's own label makes no role")
            (when (= :ci mode)
              (is (= "" (get-in sent ["Labels" "nido.clutch"])) "nor a container of the clutch's")
              (is (= "c1:/nido/code/w1" (get-in sent ["Labels" gate/owner-label])))
              (is (re-find #"name=ci-[0-9a-f]{12} " line) line))))))))

(deftest a-container-is-acted-on-by-the-id-it-was-judged-under
  (with-gate :ci (constantly (json-answer 200 {}))
    (fn [port seen]
      (doseq [r [(post "/v1.47/containers/mine/start" nil) (post "/containers/mine/exec" "{\"Cmd\":[\"x\"]}")
                 "DELETE /containers/mine?force=1&v=1 HTTP/1.1\r\nHost: d\r\n\r\n"
                 (post "/networks/ci-net/disconnect" "{\"Container\":\"mine\"}")]]
        (is (str/starts-with? (ask port r) "HTTP/1.1 200") r))
      (let [s (seen)]
        (is (= #{(str "POST /v1.47/containers/" mine-id "/start HTTP/1.1") (str "POST /containers/" mine-id "/exec HTTP/1.1")
                 (str "DELETE /containers/" mine-id "?force=1&v=1 HTTP/1.1") "POST /networks/dd/disconnect HTTP/1.1"}
               (set (map :line s))))
        (is (some #(= {"Container" mine-id} (json/parse-string (:body %))) (filter #(str/includes? (:line %) "disconnect") s)))))))

(deftest a-content-type-is-one-the-route-takes-to-the-letter
  (with-gate :ci (constantly (json-answer 200 {}))
    (fn [port seen]
      (doseq [[line t] [["POST /build" "application/x-www-form-urlencoded"] ["POST /build" "multipart/form-data; boundary=x"]
                        ["POST /build" "Application/X-Tar"] ["POST /build" "application/x-tar; a=b"] ["POST /build" "text/plain"]
                        ["POST /images/alpine/tag?repo=x&tag=y" "application/x-www-form-urlencoded"]
                        ["POST /images/create?fromImage=alpine" "application/x-www-form-urlencoded"]
                        ["POST /containers/mine/rename?name=ci-b" "multipart/form-data; boundary=x"]
                        ["POST /containers/create" "application/json; charset=utf-8"] ["POST /containers/create" "application/x-www-form-urlencoded"]
                        ;; a no-break space, which Go trims before it reads the type
                        ["POST /build" "\u00a0application/x-www-form-urlencoded"] ["POST /images/alpine/tag?repo=x" "\u00a0application/x-www-form-urlencoded"]]
              body ["" "networkmode=host"]]
        (is (str/starts-with? (ask port (str line " HTTP/1.1\r\nHost: d\r\nContent-Type: " t "\r\nContent-Length: " (count body) "\r\n\r\n" body))
                              "HTTP/1.1 403") (pr-str line t body)))
      (is (str/starts-with? (ask port "POST /images/alpine/tag?repo=x HTTP/1.1\r\nHost: d\r\nContent-Length: 3\r\n\r\na=b") "HTTP/1.1 403")
          "a body, where the route takes none, has no type that passes")
      (is (= [] (seen)) "the runtime saw none of them")
      (is (str/starts-with? (ask port "POST /containers/mine/start HTTP/1.1\r\nHost: d\r\nContent-Type: text/plain\r\nContent-Length: 0\r\n\r\n") "HTTP/1.1 200")
          "older clients say text/plain of the body they do not send")
      (is (not (re-find #"(?i)content-type" (:head (first (seen))))) "and the gate does not say it on"))))

(deftest a-large-body-streams-and-an-early-answer-to-it-reaches-the-client
  (let [build (fn [framing body] (str "POST /build HTTP/1.1\r\nHost: d\r\nContent-Type: application/x-tar\r\n" framing "\r\n\r\n" body))]
    (with-gate :clutch (constantly (json-answer 200 {}))
      (fn [port seen]
        (is (str/starts-with? (ask port (build "Transfer-Encoding: chunked" "2\r\nab\r\n1\r\nc\r\n0\r\n\r\n")) "HTTP/1.1 200"))
        (is (= ["2\r\nab\r\n1\r\nc\r\n0\r\n\r\n"] (map :body (seen))))))
    (testing "chunks not framed plainly end the build short, and the client is told why"
      (doseq [b ["2;x=y\r\nab\r\n0\r\n\r\n" "0x2\r\nab\r\n0\r\n\r\n" "2\r\nabc\r\n0\r\n\r\n" "2\r\nab\r\n0\r\nX: y\r\n\r\n" "2\nab\n0\n\n"]]
        (with-gate :clutch (constantly (json-answer 200 {}))
          (fn [port _]
            (let [r (ask port (build "Transfer-Encoding: chunked" b))]
              (is (str/starts-with? r "HTTP/1.1 403") (pr-str b r)))))))
    (testing "the runtime refuses at the head and reads no more"
      (let [dir (java.nio.file.Files/createTempDirectory "gate" (make-array java.nio.file.attribute.FileAttribute 0))
            sock (str dir "/docker.sock")
            srv (doto (java.nio.channels.ServerSocketChannel/open java.net.StandardProtocolFamily/UNIX)
                  (.bind (java.net.UnixDomainSocketAddress/of sock)))
            _ (future (try (loop [] (with-open [ch (.accept srv)]
                                      (let [head (read-until-blank (java.nio.channels.Channels/newInputStream ch))]
                                        (.write (java.nio.channels.Channels/newOutputStream ch)
                                                (.getBytes (or (known :clutch (first (str/split-lines head)))
                                                               (json-answer 400 {"message" "too much"}))))))
                             (recur))
                           (catch Exception _ nil)))
            {:keys [server port]} (gate/serve! {:port 0 :bind "127.0.0.1" :socket sock :mode :clutch :clutch "c1"})
            n 20000000]
        (try (is (str/includes? (ask port (build (str "Content-Length: " n) (apply str (repeat n "x")))) "too much"))
             (finally (.close ^java.net.ServerSocket server) (.close srv)))))))

(deftest a-client-that-waits-to-send-its-body-is-told-to
  (with-gate :clutch (constantly (json-answer 201 {}))
    (fn [port seen]
      (with-open [c (java.net.Socket. "127.0.0.1" (int port))]
        (.setSoTimeout c 5000)
        (let [o (.getOutputStream c) in (.getInputStream c) body "{\"Name\":\"nido-c1-v\"}"]
          (.write o (.getBytes (str "POST /volumes/create HTTP/1.1\r\nHost: d\r\nExpect: 100-continue\r\nContent-Type: application/json\r\nContent-Length: " (count body) "\r\n\r\n")))
          (.flush o)
          (is (= "HTTP/1.1 100 Continue\r\n\r\n" (read-until-blank in)))
          (.write o (.getBytes body)) (.flush o)
          (is (str/starts-with? (slurp in) "HTTP/1.1 201"))))
      (is (not (re-find #"(?i)expect" (:head (first (seen)))))))))

(deftest the-gate-refuses-repeats-and-answers-for-a-gone-container
  (with-gate :clutch (constantly (json-answer 200 {}))
    (fn [port seen]
      (is (str/includes? (ask port "POST /build?t=x&t=nido:abc HTTP/1.1\r\nHost: d\r\nContent-Length: 0\r\n\r\n") "repeats its parameter t"))
      (let [r (ask port (post "/containers/gone/kill" nil))]
        (is (str/starts-with? r "HTTP/1.1 404") "the runtime's own answer for a container it has no record of")
        (is (str/includes? r "No such container: gone")))
      (is (str/includes? (ask port (post "/containers/other/kill" nil)) "not one the gate acts on") "another clutch's container is still refused")
      (is (= [] (seen))))))

(defn- names-container
  "A request of every kind the gate judges by the container it names, for container `c`."
  [c]
  {"inspect"    (str "GET /containers/" c "/json HTTP/1.1\r\nHost: d\r\n\r\n")
   "stop"       (post (str "/containers/" c "/stop") nil)
   "remove"     (str "DELETE /containers/" c "?force=1 HTTP/1.1\r\nHost: d\r\n\r\n")
   "exec"       (post (str "/containers/" c "/exec") "{\"Cmd\":[\"true\"]}")
   "disconnect" (post "/networks/ci-net/disconnect" (json/generate-string {"Container" c}))})

(deftest a-container-gone-one-refused-and-one-not-read-are-three-answers
  (let [says-none #(boolean (re-find #"(?i)no such (container|object)" %))
        refuses   #(str/includes? % "is not one the gate acts on")
        unread    #(str/includes? % "could not be read, so nothing was done to it")
        ;; the runtime fails on one container, in words that must not be taken for its having none
        answer    (fn [line _ _]
                    (if (str/starts-with? line "GET /containers/stuck/json")
                      (json-answer 500 {"message" "open config: No such container: stuck"})
                      (json-answer 200 {})))
        acted     (fn [seen] (remove #(str/starts-with? (:line %) "GET ") (seen)))]
    (with-gate :clutch answer
      (fn [port seen]
        ;; ci-net is no network of the clutch's own: a disconnect is judged by its container elsewhere
        (doseq [[what kinds] {"gone" [true false false] "other" [false true false] "stuck" [false false true]}
                [verb req] (dissoc (names-container what) "disconnect")
                :let [r (ask port req)]]
          (is (= kinds [(says-none r) (refuses r) (unread r)]) (str verb " " what ": " r))
          (is (str/starts-with? r (str "HTTP/1.1 " (get {"gone" 404 "other" 403 "stuck" 502} what))) (str verb " " what)))
        (is (empty? (acted seen)) "and nothing is done to any of them")))
    (with-gate :ci answer
      (fn [port seen]
        (doseq [[verb req] (names-container "gone") :let [r (ask port req)]]
          (is (and (refuses r) (not (says-none r))) (str "CI learns of no name whether the runtime holds it: " verb " " r)))
        (doseq [[verb req] (names-container "other") :let [r (ask port req)]]
          (is (refuses r) (str verb " " r)))
        (doseq [[verb req] (names-container "stuck") :let [r (ask port req)]]
          (is (= [false false true] [(says-none r) (refuses r) (unread r)]) (str verb " " r)))
        (is (empty? (acted seen)))))))

(deftest a-network-volume-or-exec-gone-is-told-from-one-not-read
  (let [dir  (str (fs/create-temp-dir))
        seen (atom [])
        role (atom "core")
        srv  (runtime! (str dir "/s") seen
                       (fn [line _ _]
                         (cond
                           (str/includes? line asker-id)
                           (json-answer 200 {"Id" asker-id "Name" "/x" "Config" {"Labels" {"nido.clutch" "c1" "nido.role" @role}}})
                           (re-find #"^GET /(volumes|networks|exec)/\S*stuck" line) (json-answer 500 {"message" "no such network"})
                           (re-find #"^GET /exec/" line) (json-answer 404 {"message" "No such exec instance: e9"})
                           :else (or (known :clutch line) (json-answer 200 {})))))
        {:keys [server port]} (gate/serve! {:port 0 :bind "127.0.0.1" :socket (str dir "/s") :mode :clutch :clutch "c1"})
        del  (fn [path] (ask port (str "DELETE " path " HTTP/1.1\r\nHost: d\r\n\r\n")))]
    (try
      (doseq [path ["/volumes/ci-gone" "/networks/ci-gone" "/networks/nido-c1-gone"] :let [r (del path)]]
        (is (str/starts-with? r "HTTP/1.1 404") (str path " " r))
        (is (re-find #"no such (volume|network)" r) (str path " " r)))
      (doseq [r [(del "/volumes/ci-stuck") (del "/networks/ci-stuck") (del "/networks/nido-c1-stuck")
                 (ask port (post "/networks/nido-c1-stuck/connect" "{\"Container\":\"mine\"}"))
                 (ask port (post "/exec/stuck/start" "{\"Detach\":true}"))]]
        (is (str/starts-with? r "HTTP/1.1 502") r)
        (is (str/includes? r "could not be read, so nothing was done to it: the runtime answered 500") r)
        (is (not (re-find #"(?i)no such" r)) r))
      (is (str/includes? (ask port (post "/exec/e9/start" "{\"Detach\":true}")) "No such exec instance"))
      (is (str/starts-with? (ask port (post "/networks/nido-c1-gone/connect" "{\"Container\":\"mine\"}")) "HTTP/1.1 404"))
      (reset! role "verb")
      (doseq [path ["/volumes/ci-gone" "/networks/ci-gone"] :let [r (del path)]]
        (is (str/includes? r "is not one the gate removes") (str "to one that clears nothing of CI's: " r)))
      (is (empty? (remove #(str/starts-with? (:line %) "GET ") @seen)))
      (finally (.close ^java.net.ServerSocket server) (.close srv) (fs/delete-tree dir)))))

(deftest a-client-that-says-each-type-it-accepts-on-a-line-of-its-own-is-passed-on-as-it-wrote-them
  ;; the literal request of docker's Go client following events, as every `docker compose up` does
  (with-gate :ci (constantly (json-answer 200 {}))
    (fn [port seen]
      (is (str/starts-with? (ask port (str "GET /v1.51/events?filters=%7B%22label%22%3A%7B%22com.docker.compose.project%3Dci-integ-a%22%3Atrue%7D%7D HTTP/1.1\r\n"
                                           "Host: api.moby.localhost\r\nUser-Agent: Docker-Client/unknown-version (linux)\r\n"
                                           "Accept: application/jsonl\r\nAccept: application/x-ndjson;q=0.9\r\nAccept: application/json-seq;q=0.5\r\n\r\n"))
                            "HTTP/1.1 200"))
      (is (= ["Accept: application/jsonl" "Accept: application/x-ndjson;q=0.9" "Accept: application/json-seq;q=0.5"]
             (filter #(str/starts-with? % "Accept") (str/split-lines (:head (first (seen))))))))))

(deftest a-binds-missing-source-is-made-as-docker-makes-it-and-nowhere-but-in-the-askers-own
  (let [gate-image (str "sha256:" (apply str (repeat 64 "e")))
        missing "/nido/code/.ci-tmp/w1/run-checkouts/1/b1/integ-results/course-retrieval"
        there   "/nido/code/w1/resources"
        run (fn [{:keys [exit user-image] :or {exit 0 user-image gate-image}} body]
              (let [asked (atom nil)]
                (with-gate :ci
                  (fn [line _ _]
                    (cond
                      (str/starts-with? line "HEAD ") (if (str/includes? line "resources") "HTTP/1.1 200 X\r\n\r\n" "HTTP/1.1 404 X\r\n\r\n")
                      (str/starts-with? line "GET /containers/nido-c1-ci-gate/json") (json-answer 200 {"Image" user-image})
                      (str/starts-with? line "POST /containers/create") (json-answer 201 {"Id" "f0"})
                      (str/includes? line "/start") "HTTP/1.1 204 X\r\n\r\n"
                      (str/includes? line "/wait") (json-answer 200 {"StatusCode" exit})
                      :else (json-answer 200 {})))
                  (fn [port seen]
                    (reset! asked (ask port (post "/containers/create?name=ci-x" (json/generate-string body))))
                    {:answer @asked :seen (seen)}))))
        lines (fn [{:keys [seen]}] (map #(second (re-find #"^(\S+ [^ ?]+)" (:line %))) seen))
        create (fn [src] {"Image" "alpine" "HostConfig" {"Binds" [(str src ":/r:rw")]}})]
    (testing "a short bind of a missing path"
      (let [{:keys [answer seen] :as r} (run {} (create missing))
            [mk real] (filter #(str/starts-with? (:line %) "POST /containers/create") seen)
            b (json/parse-string (:body mk))]
        (is (str/starts-with? answer "HTTP/1.1 201"))
        (is (= ["POST /containers/f0/start" "POST /containers/f0/wait" "DELETE /containers/f0"]
               (filter #(str/includes? % "/f0") (sort-by {"POST /containers/f0/start" 0 "POST /containers/f0/wait" 1 "DELETE /containers/f0" 2} (lines r)))))
        (is (str/includes? (:line real) "name=ci-x"))
        (is (= [gate-image "501:20" ["mkdir"] ["-p" "--" missing]] (map b ["Image" "User" "Entrypoint" "Cmd"])))
        (is (= [{"Type" "volume" "Source" "nido-c1-code" "Target" "/nido/code/.ci-tmp/w1" "VolumeOptions" {"Subpath" ".ci-tmp/w1"}}]
               (get-in b ["HostConfig" "Mounts"])) "the asker's own directory alone is mounted")
        (is (= ["none" ["ALL"] true] (map (get b "HostConfig") ["NetworkMode" "CapDrop" "ReadonlyRootfs"])))
        (is (= "c1:/nido/code/w1" (get-in b ["Labels" gate/owner-label])) "cleared as the asker's leftovers are")))
    (testing "a source that is there starts nothing"
      (let [r (run {} (create there))]
        (is (= 1 (count (filter #(= "POST /containers/create" %) (lines r)))))))
    (testing "a long bind asks for it, or keeps failing as docker's does"
      (let [m (fn [opts] {"Image" "alpine" "HostConfig" {"Mounts" [(merge {"Type" "bind" "Source" missing "Target" "/r"} opts)]}})
            n #(count (filter #{"POST /containers/create"} (lines (run {} (m %)))))]
        (is (= 2 (n {"BindOptions" {"CreateMountpoint" true}})))
        (is (= 1 (n {})))))
    (testing "one that could not be made refuses the create, saying so"
      (let [{:keys [answer] :as r} (run {:exit 1} (create missing))]
        (is (str/includes? answer "could not be made"))
        (is (some #{"DELETE /containers/f0"} (lines r)))
        (is (= 1 (count (filter #{"POST /containers/create"} (lines r))))))
      (is (str/includes? (:answer (run {:user-image "nido:latest"} (create missing))) "this gate's own image could not be read")))
    (testing "a path of another worktree's is refused before anything is asked of it"
      (let [r (run {} (create "/nido/code/w2/x"))]
        (is (str/starts-with? (:answer r) "HTTP/1.1 403"))
        (is (= [] (lines r)))))))

(deftest a-build-joins-no-network-of-a-clutchs-and-an-unknown-parameter-is-refused
  (doseq [mode [:ci :clutch]]
    (with-gate mode (constantly (json-answer 200 {}))
      (fn [port seen]
        (doseq [q ["networkmode=nido-c1-api" "networkmode=nido-c1" "networkmode=nido-c2-api" "networkmode=host" "networkmode=Host"
                   "networkmode=container:mine" "networkmode=ci-missing" "cgroupparent=system.slice" "securityopt=seccomp=unconfined"
                   "outputs=%5B%7B%22Type%22%3A%22image%22%7D%5D" "remote=https%3A%2F%2Fx.invalid" "NetworkMode=host" "nosuch=1"]]
          (is (str/starts-with? (ask port (str "POST /build?" q " HTTP/1.1\r\nHost: d\r\nContent-Type: application/x-tar\r\nContent-Length: 0\r\n\r\n")) "HTTP/1.1 403") (str mode q)))
        (doseq [q ["fromSrc=http%3A%2F%2Fx.invalid" "fromImage=alpine&fromsrc=x"]]
          (is (str/starts-with? (ask port (post (str "/images/create?" q) nil)) "HTTP/1.1 403") q))
        (is (str/starts-with? (ask port (post "/containers/mine/start?checkpoint-dir=/etc&checkpoint=x" nil)) "HTTP/1.1 403"))
        (is (= [] (seen)))
        (is (= (if (= :ci mode) "200" "403")
               (subs (ask port "POST /build?networkmode=ci-net&shmsize=0&cgroupparent=&ulimits=null&remote= HTTP/1.1\r\nHost: d\r\nContent-Type: application/x-tar\r\nContent-Length: 0\r\n\r\n") 9 12))
            "the asker's own ci-* network, in CI alone; what a client leaves unset passes")))))

(deftest a-ci-gate-answers-no-caller-it-cannot-name
  (let [dir  (java.nio.file.Files/createTempDirectory "gate" (make-array java.nio.file.attribute.FileAttribute 0))
        sock (str dir "/docker.sock")
        ;; the CI network holds no container at the caller's address
        srv  (runtime! sock (atom []) (fn [line _ _] (json-answer 200 (if (str/includes? line "/networks/nido-c1-ci") {"Containers" {}} {}))))
        {:keys [server port]} (gate/serve! {:port 0 :bind "127.0.0.1" :socket sock :mode :ci :clutch "c1"
                                            :code-volume "nido-c1-code" :code-root "/nido/code"})]
    (try
      (is (str/starts-with? (ask port "GET /_ping HTTP/1.1\r\nHost: d\r\n\r\n") "HTTP/1.1 200") "the CLI's handshake")
      (is (str/includes? (ask port "GET /containers/json HTTP/1.1\r\nHost: d\r\n\r\n") "answers only a container of its clutch"))
      (is (str/includes? (ask port (post "/grpc" nil)) "403"))
      (finally (.close ^java.net.ServerSocket server) (.close srv)))))

(deftest a-clutchs-gate-answers-no-caller-it-cannot-name
  ;; a build's `ADD http://<gate>:2375/containers/<id>/json` is fetched from the runtime host's network
  (doseq [[what containers labels] [["an address no container holds" {} nil]
                                    ["another clutch's container" {asker-id {"IPv4Address" "127.0.0.1/16"}} {"nido.clutch" "c2" "nido.role" "core"}]
                                    ["one that says nothing of whose it is" {asker-id {"IPv4Address" "127.0.0.1/16"}} {}]]]
    (let [dir  (java.nio.file.Files/createTempDirectory "gate" (make-array java.nio.file.attribute.FileAttribute 0))
          sock (str dir "/docker.sock")
          srv  (runtime! sock (atom []) (fn [line _ _] (json-answer 200 (cond (str/includes? line "/networks/nido-c1-api") {"Containers" containers}
                                                                              (str/includes? line (str "/containers/" asker-id)) {"Id" asker-id "Config" {"Labels" labels}}
                                                                              (str/includes? line "/networks?") []
                                                                              :else {"secret" "read"}))))
          {:keys [server port]} (gate/serve! {:port 0 :bind "127.0.0.1" :socket sock :mode :clutch :clutch "c1"})]
      (try
        (is (str/starts-with? (ask port "GET /_ping HTTP/1.1\r\nHost: d\r\n\r\n") "HTTP/1.1 200") "the CLI's handshake")
        (doseq [r ["GET /containers/json HTTP/1.1\r\nHost: d\r\n\r\n" "GET /containers/mine/json HTTP/1.1\r\nHost: d\r\n\r\n"
                   "GET /info HTTP/1.1\r\nHost: d\r\n\r\n" (post "/containers/mine/kill" nil)]
                :let [a (ask port r)]]
          (is (str/includes? a "answers only a container of its clutch") (str what ": " a))
          (is (not (str/includes? a "secret")) what))
        (finally (.close ^java.net.ServerSocket server) (.close srv))))))

(deftest a-copy-into-a-container-may-say-no-content-type-and-a-build-may-not
  ;; the docker CLI's PUT …/archive carries none
  (let [put (fn [path type] (str path " HTTP/1.1\r\nHost: d\r\n" (when type (str "Content-Type: " type "\r\n"))
                                 "Transfer-Encoding: chunked\r\n\r\n2\r\nab\r\n0\r\n\r\n"))
        archive "PUT /containers/mine/archive?path=%2Fout"]
    (with-gate :ci (constantly (json-answer 200 {}))
      (fn [port seen]
        (is (str/starts-with? (ask port (put archive nil)) "HTTP/1.1 200"))
        (let [r (last (seen))]
          (is (= "2\r\nab\r\n0\r\n\r\n" (:body r)))
          (is (not (re-find #"(?i)content-type" (str (:head r)))) "and none is sent on"))
        (doseq [t ["application/x-tar" "application/tar"]]
          (is (str/starts-with? (ask port (put archive t)) "HTTP/1.1 200") t)
          (is (str/includes? (str (:head (last (seen)))) (str "Content-Type: " t)) t))
        (is (= 3 (count (seen))))
        (doseq [t ["application/x-www-form-urlencoded" "multipart/form-data; boundary=x" "application/json" "text/plain"
                   "application/octet-stream" "application/x-tar; a=b" "Application/X-Tar" "\u00a0application/x-tar" ""]]
          (is (str/starts-with? (ask port (put archive t)) "HTTP/1.1 4") (pr-str t)))
        (is (str/starts-with? (ask port (put "POST /build?t=ci-x" nil)) "HTTP/1.1 403") "a build says its type")
        (is (= 3 (count (seen))) "nothing refused is passed on")))))

(deftest a-copy-goes-into-and-out-of-the-askers-own-ci-containers-alone
  (let [cp  (fn [m c & [q]] (str m " /containers/" c "/archive?path=%2Fout" q " HTTP/1.1\r\nHost: d\r\n"
                                 (when (= "PUT" m) "Content-Type: application/x-tar\r\nTransfer-Encoding: chunked\r\n") "\r\n"
                                 (when (= "PUT" m) "2\r\nab\r\n0\r\n\r\n")))]
    (with-gate :ci (constantly "HTTP/1.1 200 OK\r\nX-Docker-Container-Path-Stat: e30=\r\nContent-Type: application/x-tar\r\nContent-Length: 0\r\n\r\n")
      (fn [port seen]
        (doseq [[m q] [["HEAD" ""] ["GET" ""] ["PUT" "&noOverwriteDirNonDir=true&copyUIDGID=1"]]
                :let [a (ask port (cp m "mine" q))]]
          (is (str/starts-with? a "HTTP/1.1 200") (str m a))
          (is (str/includes? a "X-Docker-Container-Path-Stat: e30=") m))
        (let [s (seen)]
          (is (= [(str "HEAD /containers/" mine-id "/archive?path=%2Fout HTTP/1.1") (str "GET /containers/" mine-id "/archive?path=%2Fout HTTP/1.1")]
                 (map :line (take 2 s))))
          (is (str/starts-with? (:line (last s)) (str "PUT /containers/" mine-id "/archive?")))
          (is (= "2\r\nab\r\n0\r\n\r\n" (:body (last s)))))
        (doseq [m ["HEAD" "GET" "PUT"]]
          (is (str/starts-with? (ask port (cp m "other")) "HTTP/1.1 403") (str m " of another's"))
          (is (str/starts-with? (ask port (cp m "mine" "&x=1")) "HTTP/1.1 403") (str m " with a parameter not listed")))
        (is (str/starts-with? (ask port "PUT /containers/mine/archive?path=%2F HTTP/1.1\r\nHost: d\r\nContent-Type: application/json\r\nContent-Length: 2\r\n\r\n{}") "HTTP/1.1 403"))
        (is (= 3 (count (seen))))))
    (with-gate :clutch (constantly (json-answer 200 {}))
      (fn [port seen]
        (doseq [m ["HEAD" "GET" "PUT"]] (is (str/starts-with? (ask port (cp m "mine")) "HTTP/1.1 403") m))
        (is (= [] (seen)))))))

(deftest ci-asks-for-the-hosts-ipc-namespace-and-is-given-its-own
  (let [body {"Image" "postgres:17" "HostConfig" {"IpcMode" "host" "ShmSize" 268435456}}
        hc   (get (gate/ci-rewrite ci-cfg body) "HostConfig")]
    (is (= [] (gate/create-refusals ci-cfg body {"name" "ci-x"})))
    (is (= ["private" 268435456] [(get hc "IpcMode") (get hc "ShmSize")]))
    (is (seq (gate/create-refusals ci-cfg (assoc-in body ["HostConfig" "IpcMode"] "container:x") {"name" "ci-x"})))
    (is (seq (gate/create-refusals clutch-cfg (job-create {"IpcMode" "host"}) {})) "in CI alone")
    (is (= nil (get-in (gate/ci-rewrite ci-cfg {"Image" "x"}) ["HostConfig" "IpcMode"])) "unsaid stays unsaid")))

(deftest a-container-the-gate-creates-opens-no-raw-socket
  (is (= {"HostConfig" {"CapDrop" ["NET_RAW"]}} (gate/without-raw-sockets {})))
  (is (= ["MKNOD" "NET_RAW"] (get-in (gate/without-raw-sockets {"HostConfig" {"CapDrop" ["MKNOD"]}}) ["HostConfig" "CapDrop"])))
  (doseq [c ["ALL" "all" "CAP_NET_RAW" "net_raw"]]
    (is (= [c] (get-in (gate/without-raw-sockets {"HostConfig" {"CapDrop" [c]}}) ["HostConfig" "CapDrop"]))))
  (with-gate :clutch (constantly (json-answer 201 {}))
    (fn [port seen]
      (is (str/starts-with? (ask port (post "/containers/create" (json/generate-string (assoc (job-create) "HostConfig" {})))) "HTTP/1.1 201"))
      (is (= ["NET_RAW"] (get-in (json/parse-string (:body (first (seen)))) ["HostConfig" "CapDrop"])))))
  (with-gate :ci (constantly (json-answer 201 {}))
    (fn [port seen]
      (is (str/starts-with? (ask port (post "/containers/create?name=ci-x" "{\"Image\":\"alpine\"}")) "HTTP/1.1 201"))
      (is (= ["NET_RAW"] (get-in (json/parse-string (:body (first (seen)))) ["HostConfig" "CapDrop"])) "CI's too"))))

(deftest a-classic-build-is-capped-in-memory
  (is (= {"t" "x" "memory" (str gate/ci-memory) "memswap" (str gate/ci-memory)} (gate/build-capped nil {"t" "x"})))
  (is (= {"memory" "1024" "memswap" "1024"} (gate/build-capped nil {"memory" "1024" "memswap" "-1"})))
  (doseq [m ["0" "-1" "" "999999999999999"]]
    (is (= "2048" (get (gate/build-capped 2048 {"memory" m}) "memory")) m))
  (with-gate :ci (constantly (json-answer 200 {}))
    (fn [port seen]
      (ask port "POST /build?t=ci-x HTTP/1.1\r\nHost: d\r\nContent-Type: application/x-tar\r\nContent-Length: 0\r\n\r\n")
      (is (str/includes? (:line (first (seen))) (str "memory=" gate/ci-memory))))))

(deftest only-the-clutchs-gate-removes-nidos-images-by-name-unforced
  (let [clutch {:mode :clutch :clutch "c" :privileged? true}
        ci     {:mode :ci :clutch "c"}]
    (is (seq (gate/image-delete-refusals (dissoc clutch :privileged?) "nido:abc" {}))
        "for the clutch's core alone: intake and a verb's container remove none")
    (is (= {:image-delete "nido:abc"} (gate/decide "DELETE" "/v1.47/images/nido:abc")))
    (is (= [] (gate/image-delete-refusals clutch "nido:abc" {})))
    (is (= [] (gate/image-delete-refusals clutch "nido-pin:0123" {"force" "false"})))
    (is (seq (gate/image-delete-refusals clutch "nido:abc" {"force" "1"})) "never forced")
    (is (seq (gate/image-delete-refusals clutch "alpine:3" {})) "not nido's")
    (is (seq (gate/image-delete-refusals clutch "sha256:0123abcd" {})) "never by bare id")
    (is (seq (gate/image-delete-refusals ci "nido:abc" {})) "the CI gate removes none")
    (is (seq (gate/image-delete-refusals ci "ci-thing:1" {})) "the CI gate removes none")))

(deftest no-route-of-a-gates-replaces-a-gate-and-no-caller-takes-a-gates-name
  ;; r4-core 1, decision 1: a gate's code never comes from inside the clutch
  (doseq [[m p] [["POST" "/nido/gates/replace"] ["GET" "/nido/gates"] ["POST" "/v1.47/nido/gates/replace"]]]
    (is (:refuse (gate/decide m p)) p))
  (doseq [n ["nido-c1-gate" "nido-c1-ci-gate" "nido-c1-gate-replace" "nido-c1-gate-prev" "nido-c1-ci-gate-prev" "nido-c1-signer" "nido-c1-signer-prev"]
          priv [true false]]
    (is (seq (gate/create-refusals (assoc clutch-cfg :privileged? priv) (job-create) {"name" n})) (str n " " priv))
    (is (seq (gate/act-refusals (assoc clutch-cfg :privileged? priv) {"Name" "/nido-ctr-x" "Config" {"Labels" {"nido.clutch" "c1"}}}
                                "rename" {"name" n}))
        (str "renamed to " n " " priv))))

(deftest a-caller-names-a-container-only-as-the-clutchs-or-a-job
  (doseq [priv [true false] :let [cfg (assoc clutch-cfg :privileged? priv :others ["c1" "c1-b"])
                                  mine {"Name" "/nido-ctr-x" "Config" {"Labels" {"nido.clutch" "c1"}}}]]
    (doseq [n ["nido-c1-brian-b1" "nido-ctr-0123456789abcdef"]]
      (is (= [] (gate/create-refusals cfg (job-create) {"name" n})) n)
      (is (= [] (gate/act-refusals cfg mine "rename" {"name" n})) n))
    (doseq [n ["nido-c2-core" "nido-c1-b-core" "ci-x" "postgres" "nido-ctr-x"]]
      (is (seq (gate/create-refusals cfg (job-create) {"name" n})) n)
      (is (seq (gate/act-refusals cfg mine "rename" {"name" n})) n))
    (is (= [] (gate/create-refusals cfg (job-create) {})) "unnamed, the runtime names it")))

(def ^:private core-asker {"Name" "/nido-c1-core" "Config" {"Labels" {"nido.clutch" "c1" "nido.role" "core"}}})

(deftest only-the-core-and-the-upgrader-are-the-clutchs-privileged-callers
  ;; r4-core 2, decision 2: who asks the clutch's gate is read off the container on its API network
  (is (gate/clutch-privileged? "c1" core-asker))
  (is (gate/clutch-privileged? "c1" (assoc-in core-asker ["Config" "Labels" "nido.role"] "upgrade")))
  (doseq [a [(assoc-in core-asker ["Config" "Labels" "nido.role"] "intake")
             (assoc-in core-asker ["Config" "Labels" "nido.role"] "verb")
             (update-in core-asker ["Config" "Labels"] dissoc "nido.role")
             ;; a name says nothing: a verb's container renamed is a verb's
             {"Name" "/nido-c1-upgrade" "Config" {"Labels" {"nido.clutch" "c1" "nido.role" "verb"}}}
             (assoc-in core-asker ["Config" "Labels" "nido.clutch"] "c2")
             nil]]
    (is (not (gate/clutch-privileged? "c1" a)) (pr-str a))))

(deftest intake-and-a-verb-container-cannot-take-a-roles-place
  ;; r4-core 2: the forged-upgrader route — build X, rename the core, create a new core from X,
  ;; create an upgrader on the API network — is refused at every step for any other caller
  (let [other (assoc clutch-cfg :privileged? false)
        priv  (assoc clutch-cfg :privileged? true)
        core  {"Name" "/nido-c1-core" "Config" {"Labels" {"nido.clutch" "c1" "nido.role" "core"}}}
        job   {"Name" "/nido-ctr-x" "Config" {"Labels" {"nido.clutch" "c1"}}}]
    (doseq [n ["nido-c1-core" "nido-c1-upgrade" "nido-c1-intake" "nido-c1-dashboard" "nido-c1-cli" "nido-c1-core-prev" "nido-c1-core-setup"]]
      (is (seq (gate/create-refusals other (job-create) {"name" n})) n)
      (is (= [] (gate/create-refusals priv (job-create) {"name" n})) (str "the core or the upgrader: " n)))
    (is (seq (gate/create-refusals other (job-create nil {"nido.role" "upgrade"}) {})) "a role's label")
    (is (seq (gate/create-refusals other (job-create {"NetworkMode" "nido-c1-api"}) {})) "the API network")
    (is (seq (gate/create-refusals other (assoc (job-create) "NetworkingConfig" {"EndpointsConfig" {"nido-c1-api" {}}}) {})))
    (doseq [act ["rename" "stop" "kill" "restart" "delete" "exec" "attach"]]
      (is (seq (gate/act-refusals other core act {"name" "nido-c1-core-x"})) act)
      (is (= [] (gate/act-refusals priv core act {"name" "nido-c1-core-prev"})) (str "the upgrader: " act)))
    (doseq [act ["json" "logs" "top" "stats" "changes" "wait"]]
      (is (= [] (gate/act-refusals other core act {})) (str "a read: " act)))
    (testing "putting back what an upgrade set aside: X-prev renamed to X, and started"
      (is (= [] (gate/act-refusals other (assoc core "Name" "/nido-c1-core-prev") "rename" {"name" "nido-c1-core"})))
      (is (= [] (gate/act-refusals other core "start" {})))
      (is (= [] (gate/act-refusals other (assoc core "Name" "/nido-c1-core-prev") "start" {}))
          "under its -prev name too, where a new one that cannot start holds its own")
      (is (seq (gate/act-refusals other job "rename" {"name" "nido-c1-core"})) "never a container of its own made a role")
      (is (seq (gate/act-refusals other (assoc job "Name" "/nido-c1-core-prev") "rename" {"name" "nido-c1-core"}))
          "nor one that only carries the name")
      (is (seq (gate/act-refusals other (assoc core "Name" "/nido-c1-intake-prev") "rename" {"name" "nido-c1-intake"}))
          "nor one role put in another's place"))
    (is (= [] (gate/act-refusals other job "rename" {"name" "nido-ctr-0123456789abcdef"})) "its own containers are its own")
    (is (seq (gate/query-refusals other "POST" "/v1.47/build" {"t" "nido:evil"})) "a release")
    (is (seq (gate/query-refusals other "POST" "/v1.47/images/x/tag" {"repo" "nido-census" "tag" "abc"})) "the census's")
    (is (seq (gate/query-refusals other "POST" "/v1.47/images/create" {"fromImage" "nido-runtime"})))
    (is (= [] (gate/query-refusals other "POST" "/v1.47/build" {"t" "nido-session-brian:abc"}))
        "a session's image stays a verb's to build: it chooses every session container's image anyway")
    (is (seq (gate/query-refusals other "POST" "/v1.47/build" {"t" "nido-pin:abc"})) "an anchor is no build's name")
    (is (seq (gate/query-refusals other "POST" "/v1.47/images/x/tag" {"repo" "nido-pin" "tag" "abc"})) "nor a verb's to put")
    (is (= [] (gate/query-refusals priv "POST" "/v1.47/images/x/tag" {"repo" "nido-pin" "tag" "abc"})) "the core's, by content")
    (is (= [] (gate/query-refusals other "POST" "/v1.47/images/x/tag" {"repo" "nido-ref" "tag" "abc"})) "a session image's record")))

(deftest an-anchor-goes-only-on-the-image-it-names
  (let [hex (apply str (repeat 64 "a"))]
    (is (= [] (gate/anchor-refusal {"repo" "nido-pin" "tag" hex} (str "sha256:" hex))))
    (is (seq (gate/anchor-refusal {"repo" "nido-pin" "tag" hex} (str "sha256:" (apply str (repeat 64 "b"))))))
    (is (seq (gate/anchor-refusal {"repo" "nido-pin" "tag" "latest"} "sha256:x")))
    (is (= [] (gate/anchor-refusal {"repo" "brian-ci" "tag" "x"} "sha256:x")) "no anchor named")))

(deftest a-ci-container-is-renamed-only-to-ci-and-capped-as-a-job
  ;; r4-core 4 and 9, decision 4
  (let [mine {"Name" "/ci-x" "Config" {"Labels" {gate/owner-label (:owner ci-cfg)}}}]
    (is (seq (gate/act-refusals ci-cfg mine "rename" {"name" "nido-c1-upgrade"})))
    (is (seq (gate/act-refusals ci-cfg mine "rename" {"name" "x"})))
    (is (= [] (gate/act-refusals ci-cfg mine "rename" {"name" "ci-y"}))))
  (doseq [[hc why] [[{"OomScoreAdj" -1000} "negative score"] [{"OomKillDisable" true} "kill disabled"]
                    [{"CgroupParent" "nido-jobs.slice"} "any parent in CI"] [{"CgroupParent" "system.slice"} "another slice"]]]
    (is (seq (gate/create-refusals ci-cfg {"Image" "alpine" "HostConfig" hc} {"name" "ci-x"})) why))
  (let [hc (get (gate/ci-rewrite (assoc ci-cfg :cgroup-parent "nido-jobs.slice") {"Image" "alpine" "HostConfig" {}}) "HostConfig")]
    (is (= gate/ci-memory (get hc "Memory") (get hc "MemorySwap")) "no cap asked: the Job's")
    (is (= 900 (get hc "OomScoreAdj")))
    (is (= "nido-jobs.slice" (get hc "CgroupParent"))))
  (let [hc (get (gate/ci-rewrite ci-cfg {"Image" "alpine" "HostConfig" {"Memory" (* 2 gate/ci-memory) "OomScoreAdj" 950}}) "HostConfig")]
    (is (= gate/ci-memory (get hc "Memory")) "more than the cap: the cap")
    (is (= 950 (get hc "OomScoreAdj"))))
  (let [hc (get (gate/ci-rewrite ci-cfg {"Image" "alpine" "HostConfig" {"Memory" 1024}}) "HostConfig")]
    (is (= 1024 (get hc "Memory")) "less: as asked")))

(deftest the-clutchs-gate-refuses-out-of-memory-knobs-but-for-the-core
  (doseq [hc [{"OomScoreAdj" -500} {"OomKillDisable" true} {"CgroupParent" "system.slice"}]
          priv [true false]]
    (is (seq (gate/create-refusals (assoc clutch-cfg :privileged? priv) (job-create hc) {"name" "nido-c1-x"})) (pr-str hc)))
  (is (= [] (gate/create-refusals clutch-cfg (job-create {"CgroupParent" "nido-jobs.slice" "OomScoreAdj" 900}) {}))
      "a Job's own placement")
  (is (= [] (gate/create-refusals (assoc clutch-cfg :privileged? true)
                                  (assoc-in (job-create {"OomScoreAdj" -500}) ["Labels" "nido.role"] "core")
                                  {"name" "nido-c1-core"}))
      "the clutch's core is exempt")
  (is (seq (gate/create-refusals (assoc clutch-cfg :privileged? true) (job-create {"OomScoreAdj" -500}) {"name" "nido-c1-core"}))
      "by its role, not its name"))

(deftest only-the-core-and-the-upgrader-mount-the-secrets-the-control-volume-and-the-history
  ;; round 5 decisions 3 and 4
  (let [h ["/Users/p/.nido/homes/mothership" "/Users/p/.claude/projects"]
        cfg (assoc clutch-cfg :binds ["/sys/fs/cgroup"] :history h)
        other (assoc cfg :privileged? false)
        priv (assoc cfg :privileged? true)
        vol (fn [src & [sub]] {"Mounts" [(cond-> {"Type" "volume" "Source" src "Target" "/x"}
                                           sub (assoc "VolumeOptions" {"Subpath" sub}))]})
        bind (fn [src] {"Mounts" [{"Type" "bind" "Source" src "Target" "/nido/history/x" "ReadOnly" true}]})]
    (testing "the secrets and the control volume: the core's and the upgrader's to mount"
      (doseq [hc [(vol "nido-c1-secrets") (vol "nido-c1-ctl") (vol "nido-c1-ctl" "ctl")
                  {"Binds" ["nido-c1-secrets:/s"]} {"Binds" ["nido-c1-ctl:/c"]}]]
        (is (seq (gate/create-refusals other (job-create hc) {})) (str "a verb's or intake's: " (pr-str hc)))
        (is (= [] (gate/create-refusals priv (job-create hc) {})) (str "the core's: " (pr-str hc)))))
    (testing "a verb's container mounts the control volume's images/ alone"
      (is (some #(str/includes? % "only the clutch's core") (gate/create-refusals other (job-create (vol "nido-c1-ctl" "images/..")) {})))
      (is (= [] (gate/create-refusals other (job-create (vol "nido-c1-ctl" "images")) {}))))
    (testing "renamed volumes are read from the gate's settings"
      (is (seq (gate/create-refusals (assoc other :secrets-volume "s-other") (job-create (vol "s-other")) {}))))
    (testing "a history root: bound exactly, by the core or the upgrader alone"
      (is (= [] (gate/create-refusals priv (job-create (bind "/Users/p/.nido/homes/mothership")) {})))
      (is (= [] (gate/create-refusals priv (job-create (bind "/Users/p/.claude/projects/")) {})) "a trailing slash is the root")
      (is (seq (gate/create-refusals other (job-create (bind "/Users/p/.nido/homes/mothership")) {}))))
    (testing "never a path below a root: the history trees hold absolute symlinks to host paths"
      (doseq [src ["/Users/p/.nido/homes/mothership/sessions/nido/s1/worktree"
                   "/Users/p/.claude/projects/x" "/Users/p/.claude" "/Users/p/.claude/projects/../.."]]
        (is (seq (gate/create-refusals priv (job-create (bind src)) {})) src)))
    (testing "the cgroup tree stays everyone's, read-only"
      (is (= [] (gate/create-refusals other (job-create (bind "/sys/fs/cgroup")) {}))))))

(deftest the-signers-socket-goes-only-to-what-commits-and-its-key-to-nobody
  ;; decision 18: the gate holds it, whatever an argv of nido's says
  (let [mount  (fn [src & [m]] {"Mounts" [(merge {"Type" "volume" "Source" src "Target" "/nido/signer" "ReadOnly" true} m)]})
        body   (fn [labels hc] {"Labels" (merge {"nido.clutch" "c1"} labels) "HostConfig" hc})
        socket "nido-c1-signer" key "nido-c1-signer-key"
        job    {"nido.enclosure" "nido-ctr-1"}]
    (doseq [priv [true false]
            :let [cfg (assoc clutch-cfg :privileged? priv)
                  why #(gate/create-refusals cfg %1 (or %2 {}))]]
      (testing (str "asked by " (if priv "the core or the upgrader" "intake or a verb's container"))
        (testing "a Job and a session are given the socket, read-only"
          (is (= [] (why (body job (mount socket)) nil)))
          (is (= [] (why (body {"nido.role" "session"} (mount socket)) nil))))
        (testing "a declared service, or what says nothing of itself, is not"
          (doseq [labels [{"nido.role" "service"} {"nido.role" "service" "nido.enclosure" "nido-ctr-1"} {} {"nido.role" "volume-init"}]
                  hc [(mount socket) {"Binds" [(str socket ":/s:ro")]}]]
            (is (seq (why (body labels hc) nil)) (pr-str labels hc))))
        (testing "nor a Job on the CI network, by either way of joining it"
          (is (seq (why (body job (assoc (mount socket) "NetworkMode" "nido-c1-ci")) nil)))
          (is (seq (why (assoc (body job (mount socket)) "NetworkingConfig" {"EndpointsConfig" {"nido-c1-ci" {}}}) nil))))
        (testing "nobody writes the socket's volume"
          (is (seq (why (body job (mount socket {"ReadOnly" false})) nil)))
          (is (seq (why (body job {"Binds" [(str socket ":/nido/signer:ro")]}) nil))))
        (testing "nobody mounts the key's"
          (doseq [labels [job {"nido.role" "session"} {"nido.role" "core"}]
                  hc [(mount key) {"Binds" [(str key ":/k:ro")]}]]
            (is (some #(str/includes? % "signing key") (why (body labels hc) nil)) (pr-str labels hc))))))
    (testing "a container made through the CI gate gets neither: no volume of the clutch's is a CI one"
      (let [cfg {:mode :ci :clutch "c1" :code-root "/nido/code" :root "/nido/code/w" :owner "c1:/nido/code/w"
                 :owners {"volumes" {socket {:exists? true :owner "c1:/nido/code/w"} key {:exists? true :owner "c1:/nido/code/w"}}}}]
        (doseq [v [socket key] hc [(mount v) {"Binds" [(str v ":/s")]}]]
          (is (some #(str/includes? % (str "volume " v " is not one of the CI's"))
                    (gate/create-refusals cfg {"HostConfig" hc} {"name" "ci-x"})) (pr-str hc)))))))

(deftest a-role-is-connected-or-disconnected-only-by-the-core-or-the-upgrader
  ;; r5-core 6
  (let [core {"Name" "/nido-c1-core" "Config" {"Labels" {"nido.clutch" "c1" "nido.role" "core"}}}
        sess {"Name" "/nido-c1-p-s" "Config" {"Labels" {"nido.clutch" "c1" "nido.role" "session"}}}]
    (is (seq (gate/act-refusals (assoc clutch-cfg :privileged? false) core "network" {})))
    (is (= [] (gate/act-refusals (assoc clutch-cfg :privileged? true) core "network" {})))
    (is (= [] (gate/act-refusals (assoc clutch-cfg :privileged? false) sess "network" {})))))

(deftest a-ci-container-is-capped-in-processes-and-no-build-takes-a-remote-context
  ;; r5-core 9, 10
  (is (= gate/ci-pids (get-in (gate/ci-rewrite ci-cfg {"Image" "alpine" "HostConfig" {}}) ["HostConfig" "PidsLimit"])))
  (is (= gate/ci-pids (get-in (gate/ci-rewrite ci-cfg {"Image" "alpine" "HostConfig" {"PidsLimit" -1}}) ["HostConfig" "PidsLimit"])))
  (is (= 100 (get-in (gate/ci-rewrite ci-cfg {"Image" "alpine" "HostConfig" {"PidsLimit" 100}}) ["HostConfig" "PidsLimit"])))
  (doseq [cfg [ci-cfg (assoc clutch-cfg :privileged? true)]]
    (is (seq (gate/query-refusals cfg "POST" "/v1.47/build" {"remote" "https://example.invalid/x.git"})))))

(deftest a-ci-container-has-the-environment-its-creator-gave-and-a-pid-namespace-of-its-own
  (is (= ["A=1"] (get (gate/ci-rewrite ci-cfg {"Image" "alpine" "Env" ["A=1"]}) "Env")))
  (is (not (contains? (gate/ci-rewrite ci-cfg {"Image" "alpine"}) "Env")))
  (doseq [mode ["host" "container:other"]]
    (is (seq (gate/create-refusals ci-cfg {"Image" "alpine" "HostConfig" {"PidMode" mode}} {})) mode)))

(def ^:private net-id "The id of a network a CI made." (apply str (repeat 64 "d")))

(deftest the-core-alone-clears-what-a-ci-of-its-clutch-left
  (let [core {:mode :clutch :clutch "c1" :privileged? true}
        mine "c1:/nido/code/w1"]
    (is (gate/clears-ci? core "ci-db" mine))
    (is (not (gate/clears-ci? (assoc core :privileged? false) "ci-db" mine)) "a verb's container does not")
    (is (not (gate/clears-ci? (assoc core :mode :ci) "ci-db" mine)))
    (is (not (gate/clears-ci? core "ci-db" "c1-b:/nido/code/w1")) "another clutch's")
    (is (not (gate/clears-ci? core "ci-db" nil)) "one no CI gate made")
    (is (not (gate/clears-ci? core "db" mine))))
  (doseq [role ["core" "verb"]
          ;; by its name or its id, judged alike by what the runtime says it is
          [path of] [["/containers/ci-db?force=1&v=1" "/containers/"] [(str "/containers/" mine-id "?force=1&v=1") "/containers/"]
                     ["/volumes/ci-v" "/volumes/"]
                     ["/networks/ci-n" "/networks/"] [(str "/networks/" net-id) "/networks/"]]]
    (let [dir  (str (fs/create-temp-dir))
          seen (atom [])
          l    {gate/owner-label "c1:/nido/code/w1" gate/maker-label "nido-ctr-0123456789abcdef"}
          srv  (runtime! (str dir "/s") seen
                         (fn [line _ _]
                           (cond
                             (str/starts-with? line "DELETE") "HTTP/1.1 204 No Content\r\n\r\n"
                             (str/includes? line asker-id)
                             (json-answer 200 {"Id" asker-id "Name" "/x" "Config" {"Labels" {"nido.clutch" "c1" "nido.role" role}}})
                             (re-find (re-pattern (str "^GET /containers/(ci-db|" mine-id ")/json")) line)
                             (json-answer 200 {"Id" mine-id "Name" "/ci-db" "Config" {"Labels" l}})
                             (str/starts-with? line "GET /volumes/ci-v") (json-answer 200 {"Name" "ci-v" "Labels" l})
                             (re-find (re-pattern (str "^GET /networks/(ci-n|" net-id ")")) line)
                             (json-answer 200 {"Name" "ci-n" "Id" net-id "Labels" l})
                             :else (or (known :clutch line) (json-answer 404 {"message" "none"})))))
          {:keys [server port]} (gate/serve! {:port 0 :bind "127.0.0.1" :socket (str dir "/s") :mode :clutch :clutch "c1"})]
      (try
        (let [r (ask port (str "DELETE " path " HTTP/1.1\r\nHost: d\r\n\r\n"))]
          (Thread/sleep 600)
          (is (str/starts-with? r (if (= "core" role) "HTTP/1.1 204" "HTTP/1.1 403")) (str role " " of " " r))
          (is (= (if (= "core" role) 1 0) (count (filter #(str/starts-with? (:line %) "DELETE") @seen))) (str role " " of)))
        (finally (.close ^java.net.ServerSocket server) (.close srv) (fs/delete-tree dir))))))

(deftest what-ci-creates-names-the-container-that-asked-for-it
  (is (= {:root "/nido/code/w1" :owner "c1:/nido/code/w1" :by "nido-ctr-0123456789abcdef"}
         (gate/asker-scope {:clutch "c1" :code-root "/nido/code"}
                           {"Name" "/nido-ctr-0123456789abcdef"
                            "Config" {"WorkingDir" "/nido/code/w1" "User" "501:20" "Labels" {"nido.clutch" "c1"}}})))
  (doseq [[path body] [["/containers/create?name=ci-x" "{}"] ["/volumes/create" "{\"Name\":\"ci-v\"}"] ["/networks/create" "{\"Name\":\"ci-n\"}"]]]
    (with-gate :ci (constantly (json-answer 201 {"Id" "x"}))
      (fn [port seen]
        (ask port (post path body))
        (is (= {gate/owner-label "c1:/nido/code/w1" gate/maker-label "nido-c1-verb-x"}
               (-> (seen) last :body json/parse-string (get "Labels") (select-keys [gate/owner-label gate/maker-label])))
            path))))
  (testing "which no caller says itself"
    (is (seq (gate/create-refusals ci-cfg {"Labels" {gate/maker-label "x"}} {"name" "ci-x"})))
    (is (seq (gate/volume-create-refusals ci-cfg {"Name" "ci-pgdata" "Labels" {gate/maker-label "x"}})))))

(deftest a-ci-container-is-capped-at-what-its-project-declares
  ;; decision 28: brian's Checks container peaks at 16.6 GiB, over the 12 every CI container was held to
  (let [gib   1073741824
        asker (fn [labels] (gate/asker-scope {:clutch "c1" :code-root "/nido/code"}
                                             {"Name" "/nido-ctr-0123456789abcdef"
                                              "Config" {"WorkingDir" "/nido/code/w1" "Labels" (merge {"nido.clutch" "c1"} labels)}}))
        cap   (fn [labels asked]
                (get-in (gate/ci-rewrite (merge {:code-volume "v" :code-root "/nido/code"} (asker labels))
                                         {"Image" "i" "HostConfig" (cond-> {} asked (assoc "Memory" asked))})
                        ["HostConfig" "Memory"]))
        twenty {gate/ci-memory-label (str (* 20 gib))}]
    (is (= (* 20 gib) (cap twenty nil)) "in place of the default")
    (is (= (* 20 gib) (cap twenty (* 64 gib))) "never above it")
    (is (= (* 2 gib) (cap twenty (* 2 gib))) "a lower one is kept")
    (is (= (* 12 gib) (cap {} nil)) "a project that declares none keeps 12")
    (doseq [v ["" "0" "-1" "20g" "99999999999999999999"]]
      (is (= (* 12 gib) (cap {gate/ci-memory-label v} nil)) (pr-str v)))
    (testing "no container CI makes says one, and an image's own is blanked on what the clutch makes"
      (is (seq (gate/create-refusals ci-cfg {"Labels" twenty} {"name" "ci-x"})))
      (is (= "" (get-in (gate/without-image-roles {:mode :clutch} {}) ["Labels" gate/ci-memory-label]))))))

(defn- during
  "What the runtime was asked while it still worked on the first request whose line starts with `slow`:
   `first-ask` is sent to a CI gate, and `then` once the runtime has that line, which it answers when
   `then`'s own request has reached it, or 700 ms later. Answers {:meanwhile [line …] :answers [a b]}."
  [slow answer first-ask then]
  (let [working (promise) reached (promise) open? (atom false) meanwhile (atom [])
        act? #(not (str/starts-with? % "GET "))]
    (with-gate :ci
      (fn [line head body]
        (cond
          (and (str/starts-with? line slow) (compare-and-set! open? false true))
          (do (deliver working true) (deref reached 700 nil) (reset! open? :over) (answer line head body))
          :else (do (when (and (= true @open?) (act? line)) (swap! meanwhile conj line) (deliver reached true))
                    (answer line head body))))
      (fn [port _]
        (let [a (future (ask port first-ask))]
          (deref working 5000 nil)
          (let [b (ask port then)] {:answers [@a b] :meanwhile @meanwhile}))))))

(deftest whose-a-name-is-holds-until-the-runtime-has-acted-on-it
  ;; codex finding 4: a volume has no id, so a removal by name takes whichever bears it by then
  (let [mine   {gate/owner-label "c1:/nido/code/w1"}
        delete #(str "DELETE /volumes/" % " HTTP/1.1\r\nHost: d\r\n\r\n")
        make   #(post "/volumes/create" (json/generate-string {"Name" %}))
        make-net #(post "/networks/create" (json/generate-string {"Name" %}))
        run    (fn [v] (post "/containers/create?name=ci-x" (json/generate-string {"Image" "alpine" "HostConfig" {"Binds" [(str v ":/d")] "NetworkMode" "ci-net"}})))
        answer (fn [line _ _]
                 (cond (str/starts-with? line "DELETE") "HTTP/1.1 204 No Content\r\n\r\n"
                       (str/includes? line "/start") "HTTP/1.1 204 No Content\r\n\r\n"
                       (str/starts-with? line "POST /volumes/create") (json-answer 201 {"Name" "v" "Labels" mine})
                       :else (json-answer 201 {"Id" "f0"})))]
    ;; the volume is there, and the asker's
    (with-redefs-fn {#'known (let [k @#'known] (fn [mode line] (if (str/starts-with? line "GET /volumes/ci-data") (json-answer 200 {"Name" "ci-data" "Labels" mine}) (k mode line))))}
      #(do
         (testing "none makes a volume of a name one is being removed by"
           (let [{:keys [meanwhile answers]} (during "DELETE /volumes/ci-data" answer (delete "ci-data") (make "ci-data"))]
             (is (= [] meanwhile))
             (is (= ["HTTP/1.1 204" "HTTP/1.1 201"] (map (fn [a] (subs a 0 12)) answers)) "both are done, one after the other")))
         (testing "nor removes one a container is being made with, nor makes a network of the name it joins"
           (is (= [] (:meanwhile (during "POST /containers/create" answer (run "ci-data") (delete "ci-data")))))
           (is (= [] (:meanwhile (during "POST /containers/create" answer (run "ci-data") (make-net "ci-net"))))))
         (testing "another name waits for nothing"
           (is (= ["POST /volumes/create HTTP/1.1"] (:meanwhile (during "DELETE /volumes/ci-data" answer (delete "ci-data") (make "ci-other"))))))
         (testing "nor do two containers of one stack wait for each other"
           (is (= 1 (count (:meanwhile (during "POST /containers/create" answer (run "ci-data") (run "ci-data")))))))
         (testing "a request refused, or whose client left, holds its names no longer"
           (with-gate :ci answer
             (fn [port _]
               (is (str/starts-with? (ask port (post "/volumes/create" (json/generate-string {"Name" "ci-data" "Driver" "x"}))) "HTTP/1.1 403"))
               (is (str/starts-with? (ask port (delete "ci-data")) "HTTP/1.1 204")))))))))

(deftest a-ci-container-starts-on-no-network-another-has-taken-the-name-of
  ;; the runtime keeps a created container's network by name, and looks it up as it starts
  (doseq [[owner status] {"c1:/nido/code/w1" "204" "c1:/nido/code/w2" "403"}
          verb ["start" "restart"]]
    (with-redefs-fn {#'known (let [k @#'known]
                               (fn [mode line]
                                 (cond
                                   (re-find #"^GET /containers/(mine|b{64})/json" line)
                                   (json-answer 200 {"Id" mine-id "Name" "/ci-mine" "Config" {"Labels" {gate/owner-label "c1:/nido/code/w1"}}
                                                     "HostConfig" {"NetworkMode" "ci-net"} "NetworkSettings" {"Networks" {"ci-net" {"NetworkID" ""}}}})
                                   (str/starts-with? line "GET /networks/ci-net") (json-answer 200 {"Name" "ci-net" "Id" "dd" "Labels" {gate/owner-label owner}})
                                   :else (k mode line))))}
      #(with-gate :ci (constantly "HTTP/1.1 204 No Content\r\n\r\n")
         (fn [port _]
           (is (str/starts-with? (ask port (post (str "/containers/mine/" verb) nil)) (str "HTTP/1.1 " status)) (str owner " " verb)))))))

(deftest a-build-joins-the-network-its-name-was-read-as
  (with-gate :ci (constantly (json-answer 200 {}))
    (fn [port seen]
      (ask port "POST /build?networkmode=ci-net HTTP/1.1\r\nHost: d\r\nContent-Type: application/x-tar\r\nContent-Length: 0\r\n\r\n")
      (is (re-find #"[?&]networkmode=dd( |&)" (:line (first (seen)))) "by its id, however long the build runs"))))

(deftest a-volume-is-not-the-askers-for-a-network-of-its-name
  ;; codex re-check 2: a volume and a network may bear one name, each made by another
  (let [mine {gate/owner-label "c1:/nido/code/w1"} theirs {gate/owner-label "c1:/nido/code/w2"}
        create (fn [hc] (post "/containers/create?name=ci-x" (json/generate-string {"Image" "alpine" "HostConfig" hc})))
        asked (fn [volume network hc]
                (with-redefs-fn {#'known (let [k @#'known]
                                           (fn [mode line]
                                             (cond (str/starts-with? line "GET /volumes/ci-data") (json-answer 200 {"Name" "ci-data" "Labels" volume})
                                                   (str/starts-with? line "GET /networks/ci-data") (json-answer 200 {"Name" "ci-data" "Id" "dd" "Labels" network})
                                                   :else (k mode line))))}
                  #(with-gate :ci (constantly (json-answer 201 {"Id" "f0"})) (fn [port _] (subs (ask port (create hc)) 9 12)))))
        both {"Binds" ["ci-data:/loot"] "NetworkMode" "ci-data"}]
    (is (= "403" (asked theirs mine both)) "another's volume, under a network of the asker's")
    (is (= "403" (asked mine theirs both)) "another's network, under a volume of the asker's")
    (is (= "403" (asked theirs mine {"Mounts" [{"Type" "volume" "Source" "ci-data" "Target" "/loot"}] "NetworkMode" "ci-data"})))
    (is (= "201" (asked mine mine both)))
    (is (= "201" (asked theirs mine {"NetworkMode" "ci-data"})) "what is not asked for refuses nothing")))

(deftest a-stop-or-a-restart-waits-no-longer-than-the-gate-lets-it
  ;; codex re-check 7: a negative wait has no end, and a restart holds the networks it joins meanwhile
  (doseq [mode [:ci :clutch] action ["stop" "restart"]
          [own query want] [[nil "?t=-1" "300"] [nil "?t=99999999" "300"] [nil "?t=10" "10"] [nil "?t=0" "0"]
                            [-1 "" "300"] [-1 "?t=5" "5"] [7200 "" "300"] [30 "" nil] [nil "" nil]]]
    (with-redefs-fn {#'known (let [k @#'known]
                               (fn [mode line]
                                 (if (re-find #"^GET /containers/(mine|b{64})/json" line)
                                   (json-answer 200 {"Id" mine-id "Name" (if (= :ci mode) "/ci-mine" "/nido-ctr-0123456789abcdef")
                                                     "Config" (cond-> {"Labels" (if (= :ci mode) {gate/owner-label "c1:/nido/code/w1"} {"nido.clutch" "c1"})}
                                                                own (assoc "StopTimeout" own))})
                                   (k mode line))))}
      #(with-gate mode (constantly "HTTP/1.1 204 No Content\r\n\r\n")
         (fn [port _]
           ;; what the runtime is asked, at once: the stand-in's own record comes 400 ms later
           (let [line (promise)]
             (with-redefs-fn {#'gate/head-bytes (let [h @#'gate/head-bytes] (fn [req pass] (let [b (h req pass)] (deliver line (first (str/split-lines (String. ^bytes b "ISO-8859-1")))) b)))}
               (fn []
                 (is (str/starts-with? (ask port (post (str "/containers/mine/" action query) nil)) "HTTP/1.1 204"))
                 (is (= want (second (re-find #"[?&]t=(-?\d+)" (deref line 1000 "")))) (pr-str mode action own query))))))))))

(deftest a-client-that-does-not-read-its-answer-holds-no-name-for-ever
  ;; codex-keep finding 6: the deadline closed the runtime's side alone, and the gate's write to a client
  ;; that reads nothing went on, its hold with it
  (let [asked (atom 0)
        ;; more than the sockets between take up, and at hand before the deadline
        long-answer (json-answer 201 {"Pad" (String. (byte-array 40000000 (byte 120)) "ISO-8859-1")})
        make  (post "/volumes/create" (json/generate-string {"Name" "ci-held"}))]
    (with-redefs-fn {(resolve 'nido.platform.docker-gate/held-ms) 500 (resolve 'nido.platform.docker-gate/let-go-ms) 300}
      #(with-gate :ci (fn [line _ _]
                        (if (and (str/includes? line "/volumes/create") (= 1 (swap! asked inc)))
                          long-answer
                          (json-answer 201 {"Name" "ci-held"})))
         (fn [port _]
           (with-open [s (java.net.Socket. "127.0.0.1" (int port))]
             (.write (.getOutputStream s) (.getBytes ^String make "ISO-8859-1"))
             (Thread/sleep 300)
             ;; the name is let go: asked again, it is made, not refused as still acted on
             (let [t0 (System/currentTimeMillis)]
               (is (str/starts-with? (ask port make) "HTTP/1.1 201"))
               ;; macOS lets a stuck write on by itself after five seconds; Linux never does
               (is (< (- (System/currentTimeMillis) t0) 4000)))))))))

(deftest a-runtime-that-does-not-answer-holds-no-name-for-ever
  (let [stuck (promise)
        joined {"Id" mine-id "Name" "/ci-mine" "Config" {"Labels" {gate/owner-label "c1:/nido/code/w1"}}
                "HostConfig" {"NetworkMode" "ci-net"} "NetworkSettings" {"Networks" {"ci-net" {"NetworkID" "dd"}}}}]
    (with-redefs-fn {(resolve 'nido.platform.docker-gate/held-ms) 700
                     #'known (let [k @#'known]
                               (fn [mode line] (if (re-find #"^GET /containers/(mine|b{64})/json" line) (json-answer 200 joined) (k mode line))))}
      #(with-gate :ci (fn [line _ _] (when (str/includes? line "/restart") (deref stuck 6000 nil)) (json-answer 201 {"Id" "f0"}))
         (fn [port _]
           (let [t0 (System/currentTimeMillis)
                 restart (future (ask port (post "/containers/mine/restart" nil)))]
             (Thread/sleep 200)
             (is (str/starts-with? (ask port (post "/networks/create" (json/generate-string {"Name" "ci-net"}))) "HTTP/1.1 201"))
             (is (< 400 (- (System/currentTimeMillis) t0) 4000) "once the hold's deadline has passed")
             (is (str/starts-with? @restart "HTTP/1.1 502"))
             (deliver stuck true)))))))

(deftest a-runtime-stuck-while-a-request-is-judged-holds-no-name-for-ever
  ;; the gate reads whose a name is once it holds it, and that reading had no end
  (let [stuck (promise) asked (atom 0)
        make  (post "/volumes/create" (json/generate-string {"Name" "ci-held"}))]
    (with-redefs-fn {(resolve 'nido.platform.docker-gate/held-ms) 700
                     #'known (let [k @#'known]
                               (fn [mode line]
                                 (when (and (str/starts-with? line "GET /volumes/ci-held") (= 1 (swap! asked inc))) (deref stuck 6000 nil))
                                 (k mode line)))}
      #(with-gate :ci (constantly (json-answer 201 {"Name" "ci-held"}))
         (fn [port _]
           (let [t0 (System/currentTimeMillis)
                 first-ask (future (ask port make))]
             (Thread/sleep 200)
             (is (str/starts-with? (ask port make) "HTTP/1.1 201"))
             (is (< 400 (- (System/currentTimeMillis) t0) 4000) "once the hold's deadline has passed")
             (is (str/starts-with? @first-ask "HTTP/1.1 502"))
             (is (str/includes? @first-ask "did not answer in time"))
             (deliver stuck true)))))))

(deftest a-network-is-removed-while-no-other-request-acts-by-its-name
  (let [answer (fn [line _ _] (if (str/starts-with? line "DELETE") "HTTP/1.1 204 No Content\r\n\r\n" (json-answer 201 {"Id" "f0"})))
        run    (post "/containers/create?name=ci-x" (json/generate-string {"Image" "alpine" "HostConfig" {"NetworkMode" "ci-net"}}))
        delete #(str "DELETE /networks/" % " HTTP/1.1\r\nHost: d\r\n\r\n")]
    (is (= [] (:meanwhile (during "POST /containers/create" answer run (delete "ci-net")))))
    (is (= [] (:meanwhile (during "DELETE /networks/dd" answer (delete "ci-net") run))))
    (testing "nor by an id, whose name is held"
      (with-redefs-fn {#'known (let [k @#'known] (fn [mode line] (k mode (str/replace line "GET /networks/dd " "GET /networks/ci-net "))))}
        #(is (= [] (:meanwhile (during "POST /containers/create" answer run (delete "dd")))))))
    (testing "whose it is, is read once its name is held"
      (let [reads (atom 0) mine {gate/owner-label "c1:/nido/code/w1"} theirs {gate/owner-label "c1:/nido/code/w2"}]
        (with-redefs-fn {#'known (let [k @#'known]
                                   (fn [mode line]
                                     (if (str/starts-with? line "GET /networks/ci-net")
                                       (json-answer 200 {"Name" "ci-net" "Id" "dd" "Labels" (if (= 1 (swap! reads inc)) mine theirs)})
                                       (k mode line))))}
          #(with-gate :ci answer (fn [port _] (is (str/starts-with? (ask port (delete "ci-net")) "HTTP/1.1 403")))))))))

(deftest a-signers-volume-that-is-not-there-is-made-by-no-container-that-mounts-it
  ;; the runtime makes a missing volume at a create, with what its image holds there
  (let [create (post "/containers/create?name=nido-ctr-0123456789abcdef"
                     (json/generate-string {"Image" "alpine" "Labels" {"nido.clutch" "c1" "nido.enclosure" "nido-ctr-0123456789abcdef"}
                                            "HostConfig" {"Mounts" [{"Type" "volume" "Source" "nido-c1-signer" "Target" "/nido/signer" "ReadOnly" true}]}}))]
    (doseq [[status answered] [["404" "403"] ["500" "403"] ["200" "201"]]]
      (with-redefs-fn {#'known (let [k @#'known]
                                 (fn [mode line] (if (str/starts-with? line "GET /volumes/nido-c1-signer") (json-answer status {"Name" "nido-c1-signer"}) (k mode line))))}
        #(with-gate :clutch (constantly (json-answer 201 {"Id" "f0"}))
           (fn [port _] (is (= answered (subs (ask port create) 9 12)) status)))))))

(deftest the-gate-passes-a-job-that-only-reads
  ;; as docker sends what `nido.platform.enclosure.container/run-argv` makes for one
  (let [vol (fn [src dst & [sub ro?]]
              (cond-> {"Type" "volume" "Source" src "Target" dst}
                sub (assoc "VolumeOptions" {"Subpath" sub})
                ro? (assoc "ReadOnly" true)))
        job (job-create {"NetworkMode" "default" "SecurityOpt" ["no-new-privileges"]
                         "Tmpfs" {"/nido/user" "mode=0755,exec" "/nido/home/core" "mode=0555,size=4k"}
                         "Mounts" [(vol "nido-c1-home" "/nido/home" nil true)
                                   (vol "nido-c1-code" "/nido/code" nil true)
                                   (vol "nido-c1-home" "/nido/home/r/l.log.answer" "r/l.log.answer")
                                   (vol "nido-c1-home" "/nido/home/launch/jobs/a/attempt-1" "launch/jobs/a/attempt-1")]})]
    (is (empty? (gate/create-refusals clutch-cfg job {})))))
