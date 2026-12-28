(ns site.templates-test
  (:require [jolt.time]
            [clojure.test :refer [deftest is testing]]
            [selmer.parser :as parser]
            [site.util :as util]))

(parser/set-resource-path! (clojure.java.io/resource "templates"))

(defn render [& {:as params}]
  (parser/render-file "docs.html" (merge {:title "Test" :topics []} params)))

(def base (parser/render-file "base.html" {:nav "docs"}))

(deftest navbar-brand-shows-bolt-and-wordmark
  (testing "brand shows the logo and the Jolt wordmark"
    (is (re-find #"<img[^>]+brand-logo" base))
    (is (re-find #"<span class=\"brand-name\">jolt</span>" base))))

(deftest navbar-links-can-wrap-without-label-breaks
  (testing "nav links wrap as whole items and labels never break mid-text"
    (is (re-find #"<ul class=\"links\">" base))
    (is (re-find #"\.site-nav \.links \{[^\}]*flex-wrap:\s*wrap" (slurp "resources/static/css/screen.css")))
    (is (re-find #"\.site-nav \.links a \{[^\}]*white-space:\s*nowrap" (slurp "resources/static/css/screen.css")))))

(deftest docs-sidebar-collapsible
  (let [html (render)]
    (testing "sidebar menu is toggleable and hidden by default on mobile"
      (is (re-find #"docs-sidebar-toggle" html))
      (is (re-find #"aria-expanded=\"false\"" html))
      (is (re-find #"aria-controls=\"docs-menu\"" html))
      (is (re-find #"id=\"docs-menu\"" html))
      (is (re-find #"docs-sidebar-toggle" (slurp "resources/static/js/docs.js"))))))

(deftest docs-sidebar-toc-stays-visible
  (testing "page contents (toc) remain outside the collapsible docs menu"
    (let [html (render :toc "<ol><li><a href=\"#x\">X</a></li></ol>")]
      (is (re-find #"class=\"toc\"" html))
      (is (re-find #"docs-menu" html)))))

(deftest content-does-not-widen-the-page
  (testing "tables scroll inside their own container and long words wrap"
    (is (= "<div class=\"table-scroll\"><table><tr><td>x</td></tr></table></div>"
           (util/wrap-tables "<table><tr><td>x</td></tr></table>")))
    (is (re-find #"\.table-scroll \{[^\}]*overflow-x:\s*auto" (slurp "resources/static/css/screen.css")))
    (is (re-find #"body \{[^\}]*overflow-wrap:\s*break-word" (slurp "resources/static/css/screen.css")))))
