(ns build
  "One jar for each layer, all of one version."
  (:require [clojure.java.io :as io]
            [clojure.tools.build.api :as b]
            [borkdude.gh-release-artifact :as gh]
            [deps-deploy.deps-deploy :as dd]))

(def version (format "0.1.%s" (b/git-count-revs nil)))
(def url "https://github.com/replikativ/ableger")

(def jars
  "In the order in which they need each other."
  [{:lib 'org.replikativ/ableger :dir "." :src ["src" "resources"]
    :description "Linux machines as immutable values, on gVisor, and programs in them whose effects are answered outside."}
   {:lib 'org.replikativ/ableger-konserve :dir "konserve" :src ["src"] :needs '[org.replikativ/ableger]
    :description "Archives of Ableger's machines in any konserve store."}
   {:lib 'org.replikativ/ableger-foerster :dir "foerster" :src ["src"] :needs '[org.replikativ/ableger]
    :description "Programs in Ableger's machines as Foerster models."}
   {:lib 'org.replikativ/ableger-dvergr :dir "dvergr" :src ["src"] :needs '[org.replikativ/ableger org.replikativ/ableger-konserve]
    :description "Programs of Dvergr's rooms in Ableger's machines."}])

(defn- file [{:keys [lib]}] (format "target/%s-%s.jar" (name lib) version))
(defn- classes [{:keys [lib]}] (str "target/" (name lib)))

(defn- dependencies
  "Those of the jar's own deps.edn, with the released version where that names a directory of this repository."
  [{:keys [dir needs]}]
  (merge (into {} (remove (comp :local/root val)) (:deps (read-string (slurp (io/file dir "deps.edn")))))
         (zipmap needs (repeat {:mvn/version version}))))

(defn clean [_] (b/delete {:path "target"}))

(defn jar [_]
  (clean nil)
  (doseq [{:keys [lib dir src description] :as j} jars]
    (b/write-pom {:class-dir (classes j) :lib lib :version version :basis {:libs (dependencies j)}
                  :scm {:url url :connection "scm:git:git://github.com/replikativ/ableger.git"
                        :developerConnection "scm:git:ssh://git@github.com/replikativ/ableger.git" :tag (str "v" version)}
                  :pom-data [[:description description] [:url url]
                             [:licenses [:license [:name "Apache License 2.0"] [:url "https://www.apache.org/licenses/LICENSE-2.0"]]]]})
    (b/copy-dir {:src-dirs (map #(str (io/file dir %)) src) :target-dir (classes j)})
    (b/copy-file {:src "LICENSE" :target (str (classes j) "/META-INF/LICENSE")})
    (b/jar {:class-dir (classes j) :jar-file (file j)})
    (println (file j))))

(defn- pom [{:keys [lib] :as j}] (b/pom-path {:lib lib :class-dir (classes j)}))

(defn install "Into the local Maven repository." [_]
  (jar nil)
  (doseq [j jars] (dd/deploy {:installer :local :artifact (file j) :pom-file (pom j)})))

(defn deploy "To Clojars, with CLOJARS_USERNAME and CLOJARS_PASSWORD." [_]
  (jar nil)
  (doseq [j jars] (dd/deploy {:installer :remote :artifact (file j) :pom-file (pom j)})))

(defn release "On GitHub, with GITHUB_TOKEN." [_]
  (jar nil)
  (doseq [j jars]
    (loop [waits [1 2 3 5 8 13 21]]
      (let [r (try (gh/overwrite-asset {:org "replikativ" :repo "ableger" :tag (str "v" version) :commit (b/git-process {:git-args "rev-parse HEAD"})
                                        :file (file j) :content-type "application/java-archive" :draft false})
                   (catch clojure.lang.ExceptionInfo e (if (seq waits) ::again (throw e))))]
        (if (= ::again r) (do (Thread/sleep (* 1000 (first waits))) (recur (rest waits))) (println (:url r)))))))
