(ns site.api
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [jolt.process :as process])
  (:import [clojure.lang LineNumberingPushbackReader]
           [java.io StringReader]))

(def latest-stable-url
  "https://github.com/jolt-lang/jolt/releases/latest/download/jolt-api.edn")

(def support-values
  "How a JDK member is supported. :unknown is a member the runtime inventory
   can't see either way, so it says nothing about whether the member works."
  #{:signature :arity :missing :unknown})
(def review-values #{:reviewed :candidate :excluded :unreviewed})
(def precision-values #{:signature :arity :mixed})

(defn- fail! [message path line data]
  (throw (ex-info message (merge data {:path path :line line}))))

(defn- source-line [entry]
  (get-in entry [:source :line]))

(defn- nonblank-string? [value]
  (and (string? value) (not (str/blank? value))))

(defn- validate-targets! [entry path]
  (when (contains? entry :targets)
    (let [targets (:targets entry)]
      (when-not (or (= :all targets)
                    (and (set? targets)
                         (every? nonblank-string? targets)))
        (fail! "Invalid API targets" path (source-line entry) {:targets targets})))))

(defn- validate-source!
  "Source paths are relative to the Jolt repository. An absolute one is a path
   on the machine that built the manifest: it would be published, and the link
   made from it is dead."
  [entry path]
  (doseq [key [:file :repo-file]
          :let [value (get-in entry [:source key])]
          :when (some? value)]
    (when-not (and (nonblank-string? value)
                   (not (str/starts-with? value "/"))
                   (not (str/includes? value "//")))
      (fail! "API source path must be relative to the repository"
             (conj path :source key) (source-line entry) {key value}))))

(defn- validate-arities! [entry path]
  (let [arities (:arities entry)]
    (when-not (vector? arities)
      (fail! "Member arities must be a vector" (conj path :arities)
             (source-line entry) {:arities arities}))
    (doseq [[index arity] (map-indexed vector arities)]
      (when-not (and (integer? arity) (not (neg? arity)))
        (fail! (if (and (integer? arity) (neg? arity))
                 "Invalid negative arity"
                 "Invalid arity")
               (conj path :arities index) (source-line entry) {:arity arity})))))

(defn- validate-callable! [entry path]
  (when-not (map? entry)
    (fail! "Member must be a map" path nil {:value entry}))
  (validate-arities! entry path)
  (when-not (precision-values (:precision entry))
    (fail! "Unknown member precision" (conj path :precision)
           (source-line entry) {:precision (:precision entry)}))
  (when-not (vector? (:signatures entry))
    (fail! "Member signatures must be a vector" (conj path :signatures)
           (source-line entry) {:signatures (:signatures entry)}))
  (doseq [[index signature] (map-indexed vector (:signatures entry))]
    (when-not (map? signature)
      (fail! "Signature must be a map" (conj path :signatures index)
             (source-line entry) {:value signature}))
    (when-not (#{:signature :arity} (:support signature))
      (fail! "Unknown signature support" (conj path :signatures index :support)
             (source-line entry) {:support (:support signature)})))
  (validate-targets! entry path))

(defn- validate-namespace! [namespace path]
  (when-not (map? namespace)
    (fail! "Namespace must be a map" path nil {:value namespace}))
  (when-not (nonblank-string? (:name namespace))
    (fail! "Namespace name is required" (conj path :name)
           (source-line namespace) {:name (:name namespace)}))
  (when-not (vector? (:vars namespace))
    (fail! "Namespace vars must be a vector" (conj path :vars)
           (source-line namespace) {:vars (:vars namespace)}))
  (validate-targets! namespace path)
  (validate-source! namespace path)
  (doseq [[index var-entry] (map-indexed vector (:vars namespace))]
    (let [var-path (conj path :vars index)]
      (when-not (map? var-entry)
        (fail! "Var must be a map" var-path nil {:value var-entry}))
      (when-not (nonblank-string? (:name var-entry))
        (fail! "Var name is required" (conj var-path :name)
               (source-line var-entry) {:name (:name var-entry)}))
      (validate-targets! var-entry var-path)
      (validate-source! var-entry var-path)))
  (reduce
    (fn [seen [index var-entry]]
      (let [identity [(:name namespace) (:name var-entry)]]
        (when (contains? seen identity)
          (fail! (str "duplicate var identity " (pr-str identity))
                 (conj path :vars index) (source-line var-entry) {:identity identity}))
        (conj seen identity)))
    #{}
    (map-indexed vector (:vars namespace))))

(defn- validate-public-member-name! [entry path]
  (when-not (nonblank-string? (:name entry))
    (fail! "Member name is required" (conj path :name)
           (source-line entry) {:name (:name entry)}))
  (when (re-find #"[()]" (:name entry))
    (fail! "synthetic public member names are not allowed" (conj path :name)
           (source-line entry) {:name (:name entry)})))

(defn- validate-class! [class-entry path]
  (when-not (map? class-entry)
    (fail! "Class must be a map" path nil {:value class-entry}))
  (doseq [key [:name :package]]
    (when-not (nonblank-string? (get class-entry key))
      (fail! (str "Class " (name key) " is required") (conj path key)
             (source-line class-entry) {key (get class-entry key)})))
  (when-not (#{:callable :type-only} (:support class-entry))
    (fail! "Unknown class support" (conj path :support)
           (source-line class-entry) {:support (:support class-entry)}))
  (when-not (contains? #{nil :complete :partial} (:instance-dispatch class-entry))
    (fail! "Unknown class instance-dispatch" (conj path :instance-dispatch)
           (source-line class-entry) {:instance-dispatch (:instance-dispatch class-entry)}))
  (when (and (contains? class-entry :module)
             (not (nonblank-string? (:module class-entry))))
    (fail! "Class module must be a string" (conj path :module)
           (source-line class-entry) {:module (:module class-entry)}))
  (validate-targets! class-entry path)
  (doseq [key [:constructors :fields :methods]]
    (when-not (vector? (get class-entry key))
      (fail! (str "Class " (name key) " must be a vector") (conj path key)
             (source-line class-entry) {key (get class-entry key)})))
  (when (and (contains? class-entry :extensions)
             (not (vector? (:extensions class-entry))))
    (fail! "Class extensions must be a vector" (conj path :extensions)
           (source-line class-entry) {:extensions (:extensions class-entry)}))
  (doseq [[index field] (map-indexed vector (:fields class-entry))]
    (when-not (map? field)
      (fail! "Field must be a map" (conj path :fields index) nil {:value field}))
    (validate-public-member-name! field (conj path :fields index))
    (validate-targets! field (conj path :fields index)))
  (doseq [key [:constructors :methods :extensions]
          [index member] (map-indexed vector (get class-entry key))]
    (when (or (= :methods key)
              (and (= :extensions key)
                   (not= :constructor (:kind member))))
      (when-not (map? member)
        (fail! "Member must be a map" (conj path key index) nil {:value member}))
      (validate-public-member-name! member (conj path key index)))
    (validate-callable! member (conj path key index))))

(defn- validate-coverage! [row path]
  (when-not (map? row)
    (fail! "Coverage row must be a map" path nil {:value row}))
  (doseq [key [:class :name]]
    (when-not (nonblank-string? (get row key))
      (fail! (str "Coverage " (name key) " is required") (conj path key)
             (source-line row) {key (get row key)})))
  (validate-public-member-name! row path)
  (when-not (#{:constructor :field :method} (:kind row))
    (fail! "Unknown coverage kind" (conj path :kind)
           (source-line row) {:kind (:kind row)}))
  (when-not (boolean? (:static? row))
    (fail! "Coverage static? must be a boolean" (conj path :static?)
           (source-line row) {:static? (:static? row)}))
  (when-not (vector? (:params row))
    (fail! "Coverage params must be a vector" (conj path :params)
           (source-line row) {:params (:params row)}))
  (doseq [[index parameter] (map-indexed vector (:params row))]
    (when-not (string? parameter)
      (fail! "Coverage parameter must be a string" (conj path :params index)
             (source-line row) {:parameter parameter})))
  (when-not (or (nil? (:declaring-class row))
                (nonblank-string? (:declaring-class row)))
    (fail! "Coverage declaring-class must be a string" (conj path :declaring-class)
           (source-line row) {:declaring-class (:declaring-class row)}))
  (when-not (contains? #{nil true false} (:varargs row))
    (fail! "Coverage varargs must be a boolean" (conj path :varargs)
           (source-line row) {:varargs (:varargs row)}))
  (when-not (support-values (:support row))
    (fail! "Unknown coverage support" (conj path :support)
           (source-line row) {:support (:support row)}))
  (when-not (review-values (:review row))
    (fail! "Unknown coverage review" (conj path :review)
           (source-line row) {:review (:review row)}))
  (when (and (#{:candidate :excluded} (:review row))
             (not (nonblank-string? (:reason row))))
    (fail! (str "Coverage " (name (:review row)) " requires a reason")
           path (source-line row) {:review (:review row)}))
  (validate-targets! row path))

(defn- check-duplicate! [seen identity message path line]
  (when (contains? seen identity)
    (fail! message path line {:identity identity}))
  (conj seen identity))

(defn validate-manifest! [manifest]
  (when-not (map? manifest)
    (fail! "API manifest must be a map" [] nil {:value manifest}))
  (when-not (= 1 (:schema manifest))
    (fail! "Unsupported API manifest schema" [] nil {:schema (:schema manifest)}))
  (when-not (map? (:jolt manifest))
    (fail! "Jolt release metadata is required" [:jolt] nil {:jolt (:jolt manifest)}))
  (when-not (nonblank-string? (get-in manifest [:jolt :version]))
    (fail! "Jolt version is required" [:jolt :version] nil
           {:version (get-in manifest [:jolt :version])}))
  (let [revision (get-in manifest [:jolt :revision])]
    (when-not (and (string? revision) (re-matches #"[0-9a-fA-F]{40}" revision))
      (fail! "Jolt revision must be a 40-character hexadecimal SHA"
             [:jolt :revision] nil {:revision revision})))
  (when-not (= 21 (get-in manifest [:jolt :jdk-baseline]))
    (fail! "JDK baseline must be 21" [:jolt :jdk-baseline] nil
           {:jdk-baseline (get-in manifest [:jolt :jdk-baseline])}))
  (doseq [key [:namespaces :classes :coverage]]
    (when-not (vector? (get manifest key))
      (fail! (str "Manifest " (name key) " must be a vector") [key] nil
             {key (get manifest key)})))
  (doseq [[index namespace] (map-indexed vector (:namespaces manifest))]
    (validate-namespace! namespace [:namespaces index]))
  (reduce
    (fn [seen [index namespace]]
      (check-duplicate! seen (:name namespace)
                        (str "duplicate route for namespace " (:name namespace))
                        [:namespaces index] (source-line namespace)))
    #{}
    (map-indexed vector (:namespaces manifest)))
  (doseq [[index class-entry] (map-indexed vector (:classes manifest))]
    (validate-class! class-entry [:classes index]))
  (reduce
    (fn [seen [index class-entry]]
      (check-duplicate! seen (:name class-entry)
                        (str "duplicate class " (:name class-entry))
                        [:classes index] (source-line class-entry)))
    #{}
    (map-indexed vector (:classes manifest)))
  (doseq [[index row] (map-indexed vector (:coverage manifest))]
    (validate-coverage! row [:coverage index]))
  (reduce
    (fn [seen [index row]]
      (let [identity ((juxt :class :kind :name :static? :params) row)]
        (check-duplicate! seen identity
                          (str "duplicate coverage identity " (pr-str identity))
                          [:coverage index] (source-line row))))
    #{}
    (map-indexed vector (:coverage manifest)))
  manifest)

(defn- read-edn [reader]
  (try
    (edn/read {:eof ::eof} reader)
    (catch Exception error
      (throw (ex-info (str "Could not read API manifest EDN: " (.getMessage error))
                      {:path [] :line (.getLineNumber reader)}
                      error)))))

(defn- fetch
  "The body of an http(s) URL. Jolt's io/reader only opens files, so curl does
   the request, as git does for the library versions."
  [url]
  (let [{:keys [exit out err]} (process/sh "curl" "-fsSL" url)]
    (when-not (zero? exit)
      (fail! (str "Could not download API manifest: " (str/trim err)) [] nil {:url url}))
    out))

(defn- open-source [source]
  (if (re-find #"^https?://" (str source))
    (StringReader. (fetch (str source)))
    (io/reader source)))

(defn- read-manifest [source]
  (with-open [reader (LineNumberingPushbackReader. (open-source source))]
    (let [manifest (read-edn reader)]
      (when (= ::eof manifest)
        (fail! "API manifest is empty" [] (.getLineNumber reader) {}))
      (when-not (= ::eof (read-edn reader))
        (fail! "API manifest contains trailing forms" [] (.getLineNumber reader) {}))
      manifest)))

(defn load-manifest [source]
  (if (map? source)
    (validate-manifest! source)
    (try
      (validate-manifest! (read-manifest source))
      (catch clojure.lang.ExceptionInfo error
        (throw error))
      (catch Exception error
        (throw (ex-info (str "Could not open API manifest: " (.getMessage error))
                        {:path [] :line nil}
                        error))))))

(defn- manifest-lines
  "The manifest as EDN with each namespace, class and coverage row on its own
   line, so a new release diffs entry by entry. pprint would take over ten
   seconds on a full manifest."
  [manifest]
  (let [sections [:namespaces :classes :coverage]]
    (concat
      [(str "{" (str/join ",\n " (for [[k v] (sort-by key (apply dissoc manifest sections))]
                                   (str (pr-str k) " " (pr-str v)))))]
      (for [section sections]
        (str " " (pr-str section) "\n [" (str/join "\n  " (map pr-str (get manifest section))) "]"))
      ["}"])))

(defn write-manifest! [manifest destination]
  (io/make-parents destination)
  (binding [*print-length* nil
            *print-level* nil]
    (spit destination (str (str/join "\n" (manifest-lines manifest)) "\n")))
  destination)

(defn- by-name [entries]
  (into (sorted-map) (map (fn [entry] [(:name entry) entry]) entries)))

(defn- grouped-and-sorted [key-fn entries]
  (into (sorted-map)
        (map (fn [[key values]]
               [key (vec (sort-by (juxt :kind :name :static? :params) values))]))
        (group-by key-fn entries)))

(defn index-manifest [manifest]
  {:namespaces-by-name (by-name (:namespaces manifest))
   :classes-by-name (by-name (:classes manifest))
   :packages (into (sorted-map)
                   (map (fn [[package classes]]
                          [package (vec (sort-by :name classes))]))
                   (group-by :package (:classes manifest)))
   :coverage-by-class (grouped-and-sorted :class (:coverage manifest))})
