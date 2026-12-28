(ns site.api-test
  (:require [jolt.time]
            [clojure.test :refer [deftest is testing]]
            [site.api :as api])
  (:import [java.io StringReader]))

(def fixture-path "test/fixtures/jolt-api.edn")
(def manifest (api/load-manifest fixture-path))

(def duplicate-class-fixture
  (update manifest :classes conj (second (:classes manifest))))

(def duplicate-namespace-fixture
  (update manifest :namespaces conj (first (:namespaces manifest))))

(defn validation-error [value]
  (try
    (api/validate-manifest! value)
    nil
    (catch clojure.lang.ExceptionInfo error
      error)))

(deftest loads-the-fixture
  (is (= 1 (:schema manifest)))
  (is (= "v0.0.0-test" (get-in manifest [:jolt :version])))
  (is (= "clojure.string" (get-in manifest [:namespaces 0 :name])))
  (is (= "java.lang" (get-in manifest [:classes 0 :package])))
  (is (= manifest (api/validate-manifest! manifest))))

(deftest loads-all-supported-source-types
  (let [fixture (clojure.java.io/file fixture-path)]
    (is (= manifest (api/load-manifest manifest)))
    (is (= manifest (api/load-manifest (StringReader. (slurp fixture)))))
    (is (= manifest (api/load-manifest (.toURL (.toURI fixture)))))))

(deftest exposes-the-stable-manifest-url
  (is (= "https://github.com/jolt-lang/jolt/releases/latest/download/jolt-api.edn"
         api/latest-stable-url)))

(deftest rejects-duplicate-identities-and-routes
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"duplicate"
                        (api/validate-manifest! duplicate-class-fixture)))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"duplicate route"
                        (api/validate-manifest! duplicate-namespace-fixture)))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"duplicate var"
                        (api/validate-manifest!
                          (update-in manifest [:namespaces 0 :vars]
                                     conj (get-in manifest [:namespaces 0 :vars 0])))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"duplicate coverage"
                        (api/validate-manifest!
                          (update manifest :coverage conj (first (:coverage manifest)))))))

(deftest rejects-invalid-release-metadata
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"schema"
                        (api/validate-manifest! (assoc manifest :schema 999))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"revision"
                        (api/validate-manifest! (assoc-in manifest [:jolt :revision] "short"))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"JDK baseline"
                        (api/validate-manifest! (assoc-in manifest [:jolt :jdk-baseline] 17)))))

(deftest rejects-unknown-coverage-values
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"support"
                        (api/validate-manifest!
                          (assoc-in manifest [:coverage 0 :support] :bogus))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"review"
                        (api/validate-manifest!
                          (assoc-in manifest [:coverage 0 :review] :unknown)))))

(deftest accepts-every-coverage-support-and-review-state
  (doseq [support [:signature :arity :missing :unknown]
          review [:reviewed :candidate :excluded :unreviewed]]
    (let [row (cond-> (assoc (first (:coverage manifest)) :support support :review review)
                (#{:candidate :excluded} review) (assoc :reason "Fixture rationale."))]
      (is (= row (first (:coverage (api/validate-manifest!
                                     (assoc manifest :coverage [row])))))))))

(deftest rejects-negative-arities
  (doseq [path [[:classes 0 :methods 0 :arities]
                [:classes 1 :constructors 0 :arities]
                [:classes 1 :extensions 0 :arities]]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"negative arity"
                          (api/validate-manifest! (assoc-in manifest (conj path 0) -1))))))

(deftest rejects-synthetic-public-member-names
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"synthetic"
                        (api/validate-manifest!
                          (assoc-in manifest [:classes 1 :methods 0 :name]
                                    "remove(reflect)"))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"synthetic"
                        (api/validate-manifest!
                          (assoc-in manifest [:coverage 0 :name]
                                    "remove(reflect)")))))

(deftest rejects-nameless-constructor-kind-methods
  (let [invalid (update-in manifest [:classes 1 :methods 0]
                           #(-> % (assoc :kind :constructor) (dissoc :name)))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Member name"
                          (api/validate-manifest! invalid)))
    (is (= [:classes 1 :methods 0 :name]
           (:path (ex-data (validation-error invalid)))))))

(deftest allows-nameless-constructor-extensions
  (let [constructor {:kind :constructor
                     :arities [1]
                     :varargs false
                     :precision :arity
                     :signatures []
                     :targets :all}
        validated (api/validate-manifest!
                    (assoc-in manifest [:classes 1 :extensions] [constructor]))]
    (is (= constructor (get-in validated [:classes 1 :extensions 0])))))

(deftest rejects-invalid-coverage-identity-shapes
  (doseq [[path value message expected-path]
          [[[:coverage 0 :kind] :property #"kind" [:coverage 0 :kind]]
           [[:coverage 0 :static?] "false" #"static" [:coverage 0 :static?]]
           [[:coverage 0 :params 0] {} #"parameter" [:coverage 0 :params 0]]]]
    (let [error (validation-error (assoc-in manifest path value))]
      (is (instance? clojure.lang.ExceptionInfo error))
      (is (re-find message (or (some-> error .getMessage) "")))
      (is (= expected-path (:path (ex-data error))))
      (is (contains? (ex-data error) :line)))))

(deftest rejects-candidates-and-exclusions-without-reasons
  (doseq [[index review] [[2 :candidate] [3 :excluded]]]
    (testing (name review)
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"reason"
                            (api/validate-manifest!
                              (update-in manifest [:coverage index] dissoc :reason)))))))

(deftest validation-errors-carry-path-and-line-data
  (let [schema-error (validation-error (assoc manifest :schema 999))
        var-error (validation-error
                    (update-in manifest [:namespaces 0 :vars]
                               conj (get-in manifest [:namespaces 0 :vars 0])))
        candidate-error (validation-error
                          (update-in manifest [:coverage 2] dissoc :reason))]
    (is (= [] (:path (ex-data schema-error))))
    (is (contains? (ex-data schema-error) :line))
    (is (= [:namespaces 0 :vars 1] (:path (ex-data var-error))))
    (is (= 100 (:line (ex-data var-error))))
    (is (= [:coverage 2] (:path (ex-data candidate-error))))
    (is (contains? (ex-data candidate-error) :line))))

(deftest malformed-edn-fails-with-location-data
  (let [error (try
                (api/load-manifest (StringReader. "{:schema 1\n:jolt {"))
                nil
                (catch clojure.lang.ExceptionInfo error
                  error))]
    (is error)
    (is (= [] (:path (ex-data error))))
    (is (integer? (:line (ex-data error))))))

(deftest rejects-empty-and-trailing-edn-with-location-data
  (doseq [[input message] [["" #"empty"]
                           [(str (slurp fixture-path) "\n{}") #"trailing"]]]
    (let [error (try
                  (api/load-manifest (StringReader. input))
                  nil
                  (catch clojure.lang.ExceptionInfo error
                    error))]
      (is (instance? clojure.lang.ExceptionInfo error))
      (is (re-find message (or (some-> error .getMessage) "")))
      (is (= [] (:path (ex-data error))))
      (is (integer? (:line (ex-data error)))))))

(deftest indexes-reordered-input-deterministically
  (let [with-namespace (update manifest :namespaces
                               conj (assoc (get-in manifest [:namespaces 0])
                                           :name "zeta.strings"))
        reordered (-> with-namespace
                      (update :namespaces #(vec (reverse %)))
                      (update :classes #(vec (reverse %)))
                      (update :coverage #(vec (reverse %))))
        index (api/index-manifest reordered)]
    (is (= (api/index-manifest with-namespace) index))
    (is (= ["clojure.string" "zeta.strings"]
           (keys (:namespaces-by-name index))))
    (is (= ["java.lang.String" "java.util.ArrayList"]
           (keys (:classes-by-name index))))
    (is (= [["clone" []]
            ["remove" ["int"]]
            ["remove" ["java.lang.Object"]]
            ["removeIf" ["java.util.function.Predicate"]]]
           (map (juxt :name :params)
                (get-in index [:coverage-by-class "java.util.ArrayList"]))))))

(deftest indexes-manifests-without-changing-them
  (let [before manifest
        index (api/index-manifest manifest)]
    (is (= ["clojure.string"] (keys (:namespaces-by-name index))))
    (is (= ["java.lang.String" "java.util.ArrayList"]
           (keys (:classes-by-name index))))
    (is (= ["java.lang" "java.util"] (keys (:packages index))))
    (is (= ["java.lang.String"]
           (map :name (get-in index [:packages "java.lang"]))))
    (is (= ["java.lang.String" "java.util.ArrayList"]
           (keys (:coverage-by-class index))))
    (is (= ["transform"]
           (map :name (get-in index [:coverage-by-class "java.lang.String"]))))
    (is (= before manifest))))

(deftest validates-optional-javadoc-fields
  (is (api/validate-manifest!
        (update-in manifest [:coverage 0] assoc
                   :declaring-class "java.util.AbstractCollection" :varargs true)))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"declaring-class"
                        (api/validate-manifest!
                          (assoc-in manifest [:coverage 0 :declaring-class] :x))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"varargs"
                        (api/validate-manifest!
                          (assoc-in manifest [:coverage 0 :varargs] 1)))))

(deftest rejects-source-paths-from-the-build-machine
  (doseq [source [{:file "/home/ci/jolt/stdlib/jolt/host.clj" :line 3}
                  {:file "jolt/host.clj" :repo-file "stdlib//home/ci/jolt/host.clj" :line 3}]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"source path"
                          (api/validate-manifest!
                            (assoc-in manifest [:namespaces 0 :vars 0 :source] source))))))

(deftest reports-a-failed-download
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Could not download API manifest"
                        (api/load-manifest "http://127.0.0.1:1/jolt-api.edn"))))

(deftest validates-instance-dispatch
  (doseq [value [:complete :partial]]
    (is (api/validate-manifest! (assoc-in manifest [:classes 1 :instance-dispatch] value))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"instance-dispatch"
                        (api/validate-manifest!
                          (assoc-in manifest [:classes 1 :instance-dispatch] :some)))))
