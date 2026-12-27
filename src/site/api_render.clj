(ns site.api-render
  (:require [clojure.string :as str]
            [hiccup.core :as hiccup :refer [h]]
            [markdown.core :refer [md-to-html-string]]
            [site.api :as api]))

(defn- source-url [revision {:keys [file line]}]
  (when (and revision file line)
    (str "https://github.com/jolt-lang/jolt/blob/" revision "/" file "#L" line)))

(defn- source-link [revision source]
  (when-let [url (source-url revision source)]
    [:a.api-source {:href url :target "_blank" :rel "noopener"}
     (h (str (:file source) ":" (:line source)))]))

(defn- markdown-doc [doc]
  (md-to-html-string doc))

(defn- var-signature [var-name arglist]
  (pr-str (list (symbol var-name) arglist)))

(defn- var-content [revision {:keys [name arglists doc macro dynamic source]}]
  [:section.api-var {:id name}
   [:h3 [:code (h name)]
    (when macro [:span.api-marker "macro"])
    (when dynamic [:span.api-marker "dynamic"])]
   (when (seq arglists)
     [:div.api-arglists
      (for [arglist arglists]
        [:code.api-arglist (h (var-signature name arglist))])])
   [:div.api-docstring
    (if (str/blank? doc)
      "No docstring provided"
      (markdown-doc doc))]
   (source-link revision source)])

(defn namespace-content [{:keys [name doc source vars revision]}]
  [:div.api-namespace
   (when-not (str/blank? doc)
     [:div.api-namespace-doc (markdown-doc doc)])
   (source-link revision source)
   [:section.api-var-summary
    [:h2 "Public vars"]
    [:ul.api-var-list
     (for [{var-name :name var-macro :macro var-dynamic :dynamic} (sort-by :name vars)]
       [:li
        [:a {:href (str "#" var-name)} [:code (h var-name)]]
        (when var-macro [:span.api-marker "macro"])
        (when var-dynamic [:span.api-marker "dynamic"])])]]
   (for [var-entry (sort-by :name vars)]
     (var-content revision var-entry))])

(defn- landing-content []
  [:div.api-landing
   [:p "Generated documentation for the APIs shipped in this Jolt release."]
   [:section
    [:h2 "Clojure API"]
    [:p "Browse public namespaces, vars, signatures, documentation, and source links."]
    [:a {:href "/api/clojure/"} "Browse Clojure namespaces"]]])

(defn- clojure-index-content [namespaces]
  [:div.api-index
   [:p "Public Clojure namespaces in this Jolt release."]
   [:ul.api-namespace-list
    (for [{:keys [name doc]} namespaces]
      [:li
       [:a {:href (str "/api/clojure/" name ".html")} [:code (h name)]]
       (when-not (str/blank? doc) [:p (h doc)])])]])

(def navigation
  [{:key "overview" :title "API overview" :url "/api/"}
   {:key "clojure" :title "Clojure namespaces" :url "/api/clojure/"}])

(defn- page [manifest url title section content]
  [url "api.html"
   {:nav "api"
    :title title
    :section section
    :navigation navigation
    :release (get-in manifest [:jolt :version])
    :revision (get-in manifest [:jolt :revision])
    :content (hiccup/html content)}])

(defn pages [manifest]
  (let [index (api/index-manifest manifest)
        namespaces (vals (:namespaces-by-name index))
        revision (get-in manifest [:jolt :revision])]
    (into
      [(page manifest "/api/index.html" "API Reference" "overview"
             (landing-content))
       (page manifest "/api/clojure/index.html" "Clojure Namespaces" "clojure"
             (clojure-index-content namespaces))]
      (for [namespace namespaces]
        (page manifest
              (str "/api/clojure/" (:name namespace) ".html")
              (:name namespace)
              "clojure"
              (namespace-content (assoc namespace :revision revision)))))))
