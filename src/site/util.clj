(ns site.util
  (:require [buzz-parse.html :as html]
            [hiccup.core :as hiccup]
            [jotdown.core :as jotdown]
            [jotdown.html :as jotdown-html]
            [clojure.edn :as edn]
            [clojure.java.io :refer [resource]]
            [clojure.string :as s]))

(defn slurp-resource
  "Reads a file from resources and returns its contents as a string."
  [filename]
  (slurp (resource filename)))

(defn load-doc-pages []
  (edn/read-string (slurp (resource "docpages.edn"))))

(defn node-text
  "plain text of a parsed HTML node. A heading may contain inline markup
   (`code`), whose child nodes must not reach the table of contents raw."
  [node]
  (cond
    (string? node)     node
    (map? node)        (apply str (map node-text (:content node)))
    (sequential? node) (apply str (map node-text node))
    :else              ""))

(defn slugify [text]
  (-> text
      s/lower-case
      (s/replace #"[^a-z0-9]+" "_")
      (s/replace #"^_+|_+$" "")))

(def ^:private code-entities
  [["*" "&#42;"] ["^" "&#94;"] ["_" "&#95;"] ["~" "&#126;"]
   ["[" "&#91;"] ["]" "&#93;"] ["(" "&#40;"] [")" "&#41;"]])

(defn- restore-code-entities
  "markdown-clj escaped these characters inside inline code as numeric
   entities before deriving a heading's id. Jotdown leaves them literal, so
   put the entities back when deriving the id to keep existing anchors."
  [inner]
  (s/replace inner #"(?s)<code>(.*?)</code>"
             (fn [[whole content]]
               (str "<code>"
                    (reduce (fn [text [char entity]]
                              (s/replace text char entity))
                            content
                            code-entities)
                    "</code>"))))

(defn- unescape-html
  "The characters Jotdown escapes in text, back to the characters they are."
  [text]
  (-> text
      (s/replace "&lt;" "<")
      (s/replace "&gt;" ">")
      (s/replace "&quot;" "\"")
      (s/replace "&#39;" "'")
      (s/replace "&amp;" "&")))

(defn heading-id
  "The id old markdown-clj assigned to a heading whose rendered inner HTML
   is `inner`, kept so anchors already published keep resolving. Plain
   headings keep markdown-clj's URL-encoded underscore slug; headings holding
   inline markup get a slug of their text."
  [inner]
  (let [inner (-> inner s/trim restore-code-entities)]
    (if (s/includes? inner "<")
      (slugify (s/replace inner #"<[^>]*>" ""))
      (-> (unescape-html inner)
          (s/replace #"\s+" "_")
          s/lower-case
          (java.net.URLEncoder/encode "UTF-8")))))

(defn add-heading-ids
  "Gives every heading Jotdown renders the id markdown-clj used to give it."
  [html]
  (s/replace html #"(?s)<h([1-6])>(.*?)</h\1>"
             (fn [[_ level inner]]
               (str "<h" level " id=\"" (heading-id inner) "\">"
                    inner "</h" level ">"))))

(defn- code-block-classes
  "markdown-clj gave fenced code the language itself as its class; Jotdown
   prefixes it with language-. Keep the class the stylesheet expects."
  [html]
  (s/replace html #"<pre><code class=\"language-([^\"]+)\">"
             (fn [[_ lang]] (str "<pre><code class=\"" lang "\">"))))

(defn markdown->html
  "Renders markdown with Jotdown's GitHub dialect, adding the heading ids and
   code classes the site relies on."
  [markdown]
  (-> (jotdown/parse-as markdown :github)
      jotdown/html
      add-heading-ids
      code-block-classes))

(defn wrap-tables
  "Wrap each table in a scroll container, so a table wider than a narrow
   viewport scrolls on its own instead of widening the whole page."
  [html]
  (-> html
      (s/replace "<table>" "<div class=\"table-scroll\"><table>")
      (s/replace "</table>" "</table></div>")))

(defn docstring->html
  "Renders a docstring's markdown. Docstrings write placeholders such as
   <name> outside code, so raw HTML is escaped as text instead of passed
   through. Headings get no ids; the caller has to keep them unique."
  [docstring]
  (-> (jotdown/parse-as docstring :github)
      jotdown/hiccup
      jotdown-html/hiccup->html
      code-block-classes
      wrap-tables))

(defn parse-doc [name]
  (-> (slurp-resource (str "md/" name))
      markdown->html
      wrap-tables))

(defn get-headings [content]
  (reduce
    (fn [headings node]
      (if (map? node)
        (let [{:keys [tag attrs content]} node]
          (if (and (some #{tag} [:h1 :h2 :h3]) (:id attrs))
            (conj headings node)
            (into headings (get-headings content))))
        headings))
    [] content))

(defn make-links [headings]
  (when (not-empty headings)
    (let [items
          (loop [remaining headings
                 result    []]
            (if (empty? remaining)
              result
              (let [{:keys [tag attrs] :as elm} (first remaining)
                    {id :id} attrs
                    title    (node-text elm)]
                (if (= tag :h3)
                  (let [sub-items  (take-while #(= :h3 (:tag %)) remaining)
                        rest-items (drop (count sub-items) remaining)
                        sub-links  (for [{{sid :id} :attrs :as sub} sub-items]
                                     [:li [:a {:href (str "#" sid)} (node-text sub)]])]
                    (if (seq result)
                      (recur rest-items
                             (update result (dec (count result))
                                     conj (into [:ol] sub-links)))
                      (recur rest-items
                             (into result sub-links))))
                  (recur (rest remaining)
                         (conj result [:li [:a {:href (str "#" id)} title]]))))))]
      (hiccup/html (into [:ol.contents] items)))))

(defn generate-toc [content]
  (when content
    (-> content
        html/parse-fragment
        get-headings
        make-links)))

(defn generate-docs
  "generate HTML document pages from Markdown"
  []
  (let [pages (load-doc-pages)]
    (reduce
      (fn [docs id]
        (let [doc (parse-doc id)]
          (assoc docs id {:toc (generate-toc doc) :content doc})))
      {:topics pages :docs-by-topic (reduce (fn [out [k v _]]
                                              (assoc out k v)) {} pages)}
      (map first pages))))
