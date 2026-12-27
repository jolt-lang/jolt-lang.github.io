(ns site.api-render-test
  (:require [clojure.data.json :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [hiccup.core :as hiccup]
            [me.raynes.fs :as fs]
            [selmer.parser :as parser]
            [site.api :as api]
            [site.api-render :as render]
            [site.core :as core]
            [site.llms :as llms]))

(parser/set-resource-path! (clojure.java.io/resource "templates"))

(def manifest (api/load-manifest "test/fixtures/jolt-api.edn"))
(def namespace-entry (first (:namespaces manifest)))
(def revision "0123456789abcdef0123456789abcdef01234567")

(defn namespace-html [entry]
  (hiccup/html (render/namespace-content entry)))

(defn page-triple [pages url]
  (first (filter #(= url (first %)) pages)))

(def java-routes
  ["/api/java/index.html"
   "/api/java/java.lang/index.html"
   "/api/java/java.util/index.html"
   "/api/java/java.lang/String.html"
   "/api/java/java.util/ArrayList.html"
   "/api/java/coverage.html"])

(deftest emits-clojure-and-java-routes
  (let [pages (render/pages manifest)]
    (is (= (into ["/api/index.html"
                  "/api/clojure/index.html"
                  "/api/clojure/clojure.string.html"]
                 java-routes)
           (mapv first pages)))
    (is (every? #(= "api.html" (second %)) pages))
    (is (every? #(= "api" (:nav (nth % 2))) pages))))

(deftest renders-namespace-vars-and-revision-pinned-source-links
  (let [[_ _ params] (page-triple (render/pages manifest)
                                  "/api/clojure/clojure.string.html")
        html (:content params)]
    (is (str/includes? html "String utilities."))
    (is (str/includes? html "(join [separator coll])"))
    (is (str/includes? html "(join [coll])"))
    (is (str/includes? html "Joins collection items into a string."))
    (is (str/includes?
          html
          (str "https://github.com/jolt-lang/jolt/blob/" revision
               "/stdlib/clojure/string.clj#L100")))))

(deftest prefers-repository-source-paths-when-present
  (let [repo-manifest (update-in manifest [:namespaces 0 :vars 0 :source]
                                 assoc :file "clojure/string.clj"
                                       :repo-file "stdlib/clojure/string.clj")
        [_ _ params] (page-triple (render/pages repo-manifest)
                                  "/api/clojure/clojure.string.html")
        html (:content params)]
    (is (str/includes?
          html
          (str "https://github.com/jolt-lang/jolt/blob/" revision
               "/stdlib/clojure/string.clj#L100")))
    (is (str/includes? html "clojure/string.clj:100"))))

(deftest legacy-file-only-source-links-are-preserved
  (let [html (namespace-html (assoc namespace-entry :revision revision))]
    (is (str/includes?
          html
          (str "https://github.com/jolt-lang/jolt/blob/" revision
               "/stdlib/clojure/string.clj#L100")))
    (is (str/includes? html ">stdlib/clojure/string.clj:100</a>"))))

(deftest source-less-vars-render-without-source-links
  (let [entry (update namespace-entry :vars
                      (fn [vars] (mapv #(dissoc % :source) vars)))
        html (namespace-html (assoc entry :revision revision))
        join-html (re-find #"(?s)<section class=\"api-var\" id=\"join\">.*?</section>"
                           html)]
    (is join-html)
    (is (not (str/includes? (or join-html "") "api-source")))
    (is (not (str/includes? (or join-html "")
                            "github.com/jolt-lang/jolt/blob")))))

(deftest renders-markdown-and-var-metadata-markers
  (let [entry (update-in namespace-entry [:vars 0]
                         assoc :macro true :dynamic true :doc "Joins **collections**.")
        html (namespace-html entry)]
    (is (str/includes? html "<strong>collections</strong>"))
    (is (re-find #"(?i)>macro<" html))
    (is (re-find #"(?i)>dynamic<" html))))

(deftest renders-undocumented-vars-and-escapes-names-and-signatures
  (let [entry (assoc namespace-entry :vars
                     [{:name "<tag>&'"
                       :arglists [['x]]
                       :doc nil
                       :macro false
                       :dynamic false}])
        html (namespace-html entry)]
    (is (str/includes? html "No docstring provided"))
    (is (str/includes? html "&lt;tag&gt;&amp;"))
    (is (re-find #"(&#39;|&#x27;|&apos;)" html))
    (is (not (str/includes? html "<tag>&'")))))

(deftest sorts-namespaces-and-generates-deterministically
  (let [added-namespace (assoc namespace-entry :name "aaa.core")
        reordered (-> manifest
                      (update :namespaces conj added-namespace)
                      (update :namespaces #(vec (reverse %))))
        pages (render/pages reordered)
        index-html (:content (nth (page-triple pages "/api/clojure/index.html") 2))]
    (is (= (into ["/api/index.html"
                  "/api/clojure/index.html"
                  "/api/clojure/aaa.core.html"
                  "/api/clojure/clojure.string.html"]
                 java-routes)
           (mapv first pages)))
    (is (< (str/index-of index-html "aaa.core")
           (str/index-of index-html "clojure.string")))
    (is (= pages (render/pages reordered)))
    (is (= (render/pages manifest) (render/pages manifest)))))

(deftest api-layout-renders-release-navigation-and-safe-content
  (let [[_ template params] (page-triple (render/pages manifest) "/api/index.html")
        html (parser/render-file template
                                 (assoc params :page template :canonical "/api/"))
        base (parser/render-file "base.html" {:nav "api"})]
    (testing "shared docs navigation behavior"
      (is (str/includes? html "docs-layout"))
      (is (str/includes? html "id=\"docs-menu\""))
      (is (str/includes? html "/js/docs.js")))
    (testing "manifest release metadata"
      (is (str/includes? html "v0.0.0-test"))
      (is (str/includes? html revision)))
    (testing "top-level API navigation"
      (is (re-find #"<li class=\"selected\"><a href=\"/api/\">API</a></li>" base)))))


(defn page-html [pages url]
  (or (some-> (page-triple pages url) (nth 2) :content) ""))

(def array-list (second (:classes manifest)))
(def string-class (first (:classes manifest)))
(def array-list-url "/api/java/java.util/ArrayList.html")
(def string-url "/api/java/java.lang/String.html")

(deftest exposes-java-content-renderers
  (doseq [[symbol args] [['class-content [array-list []]]
                         ['coverage-content [manifest]]]]
    (let [render-fn (ns-resolve 'site.api-render symbol)]
      (is (ifn? render-fn) (str symbol " is public"))
      (when render-fn
        (is (vector? (apply render-fn args)))))))

(deftest java-index-links-to-packages-classes-and-coverage
  (let [pages (render/pages manifest)
        index-html (page-html pages "/api/java/index.html")
        package-html (page-html pages "/api/java/java.util/index.html")
        landing-html (page-html pages "/api/index.html")]
    (is (str/includes? index-html "/api/java/java.util/"))
    (is (str/includes? index-html "/api/java/coverage.html"))
    (is (str/includes? package-html "/api/java/java.util/ArrayList.html"))
    (is (str/includes? landing-html "/api/java/"))))

(deftest array-list-groups-all-member-kinds-and-links-to-jdk-21
  (let [entry (-> array-list
                  (assoc :fields [{:name "fixtureField" :targets :all}])
                  (update :methods conj
                          {:name "fixtureStatic"
                           :static? true
                           :arities [0]
                           :varargs false
                           :precision :arity
                           :signatures []
                           :origin :registry
                           :targets :all}))
        fixture (api/load-manifest
                  (assoc manifest :classes [entry]
                         :coverage [{:class "java.util.ArrayList"
                                     :kind :method
                                     :name "fixtureStatic"
                                     :static? true
                                     :params []
                                     :return "void"
                                     :support :arity
                                     :review :reviewed}]))
        html (page-html (render/pages fixture) array-list-url)
        headings ["Constructors" "Fields" "Static methods" "Instance methods"]]
    (is (str/includes?
          html
          "https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/ArrayList.html"))
    (doseq [heading headings]
      (is (str/includes? html (str ">" heading "<"))))
    (is (str/includes? html "fixtureField"))
    (is (str/includes? html "fixtureStatic"))
    (let [positions (map #(str/index-of html %) headings)]
      (is (and (every? some? positions) (apply < positions))))))

(deftest jolt-only-methods-render-only-as-extensions-without-jdk-links
  (let [entry (update array-list :methods conj (first (:extensions array-list)))
        fixture (api/load-manifest (assoc manifest :classes [entry]))
        html (page-html (render/pages fixture) array-list-url)
        instance-start (str/index-of html "id=\"instance-methods\"")
        extensions-start (str/index-of html ">Jolt extensions<")
        official-html (subs html instance-start extensions-start)
        extension-html (subs html extensions-start)]
    (is (not (str/includes? official-html ">add!<")))
    (is (str/includes? extension-html ">add!<"))
    (is (= 1 (count (re-seq #"<h3><code>add!</code></h3>" html))))
    (is (not (str/includes? extension-html "api-jdk-link")))))

(deftest overloads-render-honest-support-labels-and-stable-distinct-anchors
  (let [html (page-html (render/pages manifest) array-list-url)
        anchors (map second (re-seq #"id=\"([^\"]*remove-1-[0-9a-f]{12})\"" html))]
    (is (str/includes? html "remove(int)"))
    (is (str/includes? html "exact signature"))
    (is (str/includes? html "arity-level support"))
    (is (str/includes? html "Supported arities"))
    (is (str/includes? html "#remove(java.lang.Object)"))
    (is (str/includes? html "#removeIf(java.util.function.Predicate)"))
    (is (not (str/includes? html "remove(java.lang.Object)</code>")))
    (is (= 2 (count anchors)))
    (is (= 2 (count (distinct anchors))))
    (is (= anchors
           (map second
                (re-seq #"id=\"([^\"]*remove-1-[0-9a-f]{12})\""
                        (page-html (render/pages manifest) array-list-url)))))))

(deftest type-only-classes-describe-the-type-model-without-callable-claims
  (let [html (page-html (render/pages manifest) string-url)]
    (is (str/includes? html "type model only"))
    (is (not (str/includes? html "exact signature")))
    (is (not (str/includes? html "arity-level support")))
    (is (not (str/includes? html "Instance methods")))
    (is (not (str/includes? html ">length<")))))

(deftest targets-appear-only-for-platform-specific-members
  (let [html (page-html (render/pages manifest) array-list-url)]
    (is (= 1 (count (re-seq #"class=\"api-target\"" html))))
    (is (str/includes? html "x86_64-linux"))
    (is (not (str/includes? html "aarch64-macos")))))

(deftest coverage-separates-review-states-without-a-jdk-percentage
  (let [html (page-html (render/pages manifest) "/api/java/coverage.html")
        candidate (str/index-of html "id=\"coverage-candidate\"")
        excluded (str/index-of html "id=\"coverage-excluded\"")
        unreviewed (str/index-of html "id=\"coverage-unreviewed\"")]
    (is candidate)
    (is excluded)
    (is unreviewed)
    (is (and candidate excluded unreviewed
             (< candidate excluded unreviewed)))
    (is (str/includes? html "Collection siblings already support cloning."))
    (is (str/includes? html "Excluded by the fixture coverage policy."))
    (is (str/includes? html "removeIf"))
    (is (not (str/includes? html "%")))))

(deftest java-pages-have-no-duplicate-ids-and-generate-deterministically
  (let [pages (render/pages manifest)]
    (doseq [url java-routes]
      (let [ids (map second (re-seq #"id=\"([^\"]+)\"" (page-html pages url)))]
        (is (= (count ids) (count (distinct ids))) url)))
    (is (= pages (render/pages manifest)))))

(defn class-html-for [entry]
  (let [fixture (api/load-manifest (assoc manifest :classes [entry] :coverage []))]
    (page-html (render/pages fixture)
               (str "/api/java/" (:package entry) "/"
                    (subs (:name entry) (inc (count (:package entry)))) ".html"))))

(deftest jdk-links-use-module-data-and-conservative-java-base-fallbacks
  (testing "explicit non-base module"
    (let [html (class-html-for (assoc array-list :module "java.sql"))]
      (is (str/includes? html "/java.sql/java/util/ArrayList.html"))))
  (testing "known java.base package without explicit module"
    (let [html (class-html-for (dissoc string-class :module))]
      (is (str/includes?
            html
            "https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/lang/String.html"))))
  (testing "non-base java package without module data"
    (let [entry (assoc string-class :name "java.sql.Connection" :package "java.sql")
          html (class-html-for (dissoc entry :module))]
      (is (not (str/includes? html "docs.oracle.com"))))))


(deftest renders-nameless-constructor-extensions
  (let [entry (assoc array-list :extensions
                     [{:kind :constructor
                       :arities [1]
                       :varargs false
                       :precision :arity
                       :signatures []
                       :targets :all}])
        html (class-html-for entry)]
    (is (str/includes? html "Jolt extensions"))
    (is (str/includes? html "ArrayList/1"))))

(deftest llms-pages-share-routes-content-and-release-metadata
  (let [llms-pages (ns-resolve 'site.api-render 'llms-pages)
        entries (when llms-pages (llms-pages manifest))
        by-url (into {} (map (juxt :url identity) entries))
        namespace-entry (get by-url "/api/clojure/clojure.string.html")
        class-entry (get by-url array-list-url)
        namespace-content (or (:content namespace-entry) "")
        class-content (or (:content class-entry) "")]
    (is (ifn? llms-pages) "llms-pages is public")
    (is (= (mapv first (render/pages manifest)) (mapv :url entries)))
    (is (= "clojure.string" (:title namespace-entry)))
    (is (str/includes? namespace-content "Joins collection items into a string."))
    (is (str/includes? class-content "remove(int)"))
    (doseq [content [namespace-content class-content]]
      (is (str/includes? content "v0.0.0-test"))
      (is (str/includes? content revision)))))

(deftest writes-deterministic-raw-manifest-edn
  (let [write-manifest! (ns-resolve 'site.api 'write-manifest!)
        destination (java.io.File/createTempFile "jolt-api" ".edn")]
    (try
      (is (ifn? write-manifest!) "write-manifest! is public")
      (when write-manifest!
        (write-manifest! manifest (.getPath destination))
        (let [first-output (slurp destination)]
          (is (= manifest (edn/read-string first-output)))
          (is (str/includes? first-output "v0.0.0-test"))
          (is (str/includes? first-output revision))
          (write-manifest! manifest (.getPath destination))
          (is (= first-output (slurp destination)))))
      (finally
        (.delete destination)))))

(deftest directory-urls-resolve-to-index-pages
  (let [handler (core/wrap-index identity)]
    (doseq [[uri expected] [["/" "/index.html"]
                            ["/api/" "/api/index.html"]
                            ["/api/clojure/" "/api/clojure/index.html"]
                            ["/api/java/" "/api/java/index.html"]
                            ["/api/java/java.util/" "/api/java/java.util/index.html"]
                            ["/api/java/java.util/ArrayList.html"
                             "/api/java/java.util/ArrayList.html"]]]
      (is (= expected (:uri (handler {:uri uri})))))))

(deftest check-api-validates-without-generating-the-site
  (let [generate-calls (atom 0)
        output (with-redefs [core/generate! #(swap! generate-calls inc)]
                 (try
                   (with-out-str
                     (core/-main "check-api" "test/fixtures/jolt-api.edn"))
                   (catch Exception _ "")))]
    (is (= "API manifest valid: 1 namespaces, 2 classes\n" output))
    (is (zero? @generate-calls))))

(defn temporary-output-directory []
  (.getAbsolutePath
    (.toFile
      (java.nio.file.Files/createTempDirectory
        "site-api-generate"
        (make-array java.nio.file.attribute.FileAttribute 0)))))

(deftest generate-writes-integrated-api-outputs-to-the-configured-directory
  (let [output-directory (temporary-output-directory)
        load-manifest api/load-manifest]
    (try
      (with-redefs [core/output-dir output-directory
                    api/load-manifest (fn [_] (load-manifest "test/fixtures/jolt-api.edn"))
                    llms/versions-document (constantly nil)]
        (core/generate!))
      (let [raw-manifest (slurp (str output-directory "/api/jolt-api.edn"))
            search-documents (json/read-str
                               (slurp (str output-directory "/search-documents.json"))
                               :key-fn keyword)
            api-documents (filter #(str/starts-with? (:href %) "/api/") search-documents)
            full-document (slurp (str output-directory "/llms-full.txt"))]
        (is (= manifest (edn/read-string raw-manifest)))
        (is (some #(= "/api/clojure/clojure.string.html#join" (:href %)) api-documents))
        (is (some #(= "/api/java/java.util/ArrayList.html#instance-methods" (:href %))
                  api-documents))
        (is (seq api-documents))
        (is (every? #(= "v0.0.0-test" (:release %)) api-documents))
        (is (every? #(= revision (:revision %)) api-documents))
        (is (str/includes? full-document
                           "Source: https://jolt-lang.net/api/clojure/clojure.string.html"))
        (is (str/includes? full-document
                           "Source: https://jolt-lang.net/api/java/java.util/ArrayList.html"))
        (is (str/includes? full-document "Jolt release: v0.0.0-test"))
        (is (str/includes? full-document (str "Source revision: `" revision "`")))
        (doseq [path ["/api/index.html"
                      "/api/clojure/clojure.string.html"
                      "/llms-full.txt"]]
          (is (not (re-find #"(?m)[ \t]+$"
                            (slurp (str output-directory path)))))))
      (finally
        (fs/delete-dir output-directory)))))

(deftest malformed-manifest-preserves-existing-output-directory
  (let [output-directory (temporary-output-directory)
        sentinel (str output-directory "/sentinel.txt")
        load-manifest api/load-manifest
        malformed (assoc manifest :schema 999)]
    (try
      (spit sentinel "pre-existing output")
      (with-redefs [core/output-dir output-directory
                    api/load-manifest (fn [_] (load-manifest malformed))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"schema"
                              (core/generate!))))
      (is (= "pre-existing output" (slurp sentinel)))
      (is (= ["sentinel.txt"] (sort (.list (java.io.File. output-directory)))))
      (finally
        (fs/delete-dir output-directory)))))
