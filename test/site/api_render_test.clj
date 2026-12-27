(ns site.api-render-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [hiccup.core :as hiccup]
            [selmer.parser :as parser]
            [site.api :as api]
            [site.api-render :as render]))

(parser/set-resource-path! (clojure.java.io/resource "templates"))

(def manifest (api/load-manifest "test/fixtures/jolt-api.edn"))
(def namespace-entry (first (:namespaces manifest)))
(def revision "0123456789abcdef0123456789abcdef01234567")

(defn namespace-html [entry]
  (hiccup/html (render/namespace-content entry)))

(defn page-triple [pages url]
  (first (filter #(= url (first %)) pages)))

(deftest emits-only-the-initial-clojure-routes
  (let [pages (render/pages manifest)]
    (is (= ["/api/index.html"
            "/api/clojure/index.html"
            "/api/clojure/clojure.string.html"]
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
    (is (= ["/api/index.html"
            "/api/clojure/index.html"
            "/api/clojure/aaa.core.html"
            "/api/clojure/clojure.string.html"]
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
