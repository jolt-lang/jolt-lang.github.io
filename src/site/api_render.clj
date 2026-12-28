(ns site.api-render
  (:require [clojure.string :as str]
            [hiccup.core :as hiccup :refer [h]]
            [site.api :as api]
            [site.util :as util]))

(defn- source-url [revision {:keys [file repo-file line]}]
  (when (and revision (or repo-file file) line)
    (str "https://github.com/jolt-lang/jolt/blob/" revision "/" (or repo-file file) "#L" line)))

(defn- source-link [revision source]
  (when-let [url (source-url revision source)]
    [:a.api-source {:href url :target "_blank" :rel "noopener"}
     (h (str (:file source) ":" (:line source)))]))

(defn- short-hash
  "Twelve hex digits of the 64-bit FNV-1a hash of `value` as printed. It only
   keeps anchors apart, and Jolt has no MessageDigest without OpenSSL."
  [value]
  (let [hash (reduce (fn [hash b]
                       (unchecked-multiply (bit-xor hash (bit-and (long b) 0xff))
                                           0x100000001b3))
                     (unchecked-long 0xcbf29ce484222325)
                     (.getBytes (pr-str value) "UTF-8"))]
    (subs (format "%016x" hash) 0 12)))

(defn- anchor-slug [value]
  (let [slug (str/replace value #"[^A-Za-z0-9_-]+" "-")]
    (if (= value slug)
      slug
      (str slug "-" (short-hash value)))))

(defn- restore-earmuffs
  "Markdown reads *out* as emphasis. Put the asterisks back around the names of
   dynamic vars."
  [html dynamic-names]
  (str/replace html #"<em>([^<\s]+)</em>"
               (fn [[whole text]]
                 (let [earmuffed (str "*" text "*")]
                   (if (contains? dynamic-names earmuffed) earmuffed whole)))))

(defn- unlink-relative
  "Links in docstrings that are relative to their own repository (a README, say)
   lead nowhere on this site, so keep only their text."
  [html]
  (str/replace html #"(?s)<a href=\"(?!https?:|mailto:|#)[^\"]*\"[^>]*>(.*?)</a>"
               (fn [[_ text]] text)))

(defn- markdown-doc [prefix doc dynamic-names]
  (let [heading-index (atom 0)
        prefix (anchor-slug prefix)]
    (str/replace (-> (util/docstring->html doc)
                     (restore-earmuffs (set dynamic-names))
                     unlink-relative)
                 #"<h([23])(?![^>]*\bid=)([^>]*)>"
                 (fn [[_ level attrs]]
                   (str "<h" level " id=\"" prefix "-heading-"
                        (swap! heading-index inc) "\"" attrs ">")))))

(defn- var-signature [var-name arglist]
  (pr-str (list (symbol var-name) arglist)))

(defn- var-content [revision dynamic-names {:keys [name arglists doc macro dynamic source]}]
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
      (markdown-doc (str name "-doc") doc dynamic-names))]
   (source-link revision source)])

(defn namespace-content [{:keys [name doc source vars revision dynamic-names]}]
  [:div.api-namespace
   (when-not (str/blank? doc)
     [:div.api-namespace-doc (markdown-doc (str name "-namespace-doc") doc dynamic-names)])
   (source-link revision source)
   [:section.api-var-summary {:id "public-vars"}
    [:h2 "Public vars"]
    [:ul.api-var-list
     (for [{var-name :name var-macro :macro var-dynamic :dynamic} (sort-by :name vars)]
       [:li
        [:a {:href (str "#" var-name)} [:code (h var-name)]]
        (when var-macro [:span.api-marker "macro"])
        (when var-dynamic [:span.api-marker "dynamic"])])]]
   (for [var-entry (sort-by :name vars)]
     (var-content revision dynamic-names var-entry))])

(def ^:private support-labels
  {:signature "exact signature"
   :arity "arity-level support"
   :missing "missing"
   :unknown "not verified"})

(def ^:private partial-dispatch-note
  "The runtime inventory can't see every instance method of this class, so some JDK methods may work without being listed here.")

(def ^:private java-base-packages
  #{"java.io" "java.lang" "java.lang.annotation" "java.lang.invoke"
    "java.lang.ref" "java.lang.reflect" "java.math" "java.net" "java.nio"
    "java.nio.channels" "java.nio.channels.spi" "java.nio.charset"
    "java.nio.charset.spi" "java.nio.file" "java.nio.file.attribute"
    "java.nio.file.spi" "java.security" "java.security.cert"
    "java.security.interfaces" "java.security.spec" "java.text"
    "java.text.spi" "java.time" "java.time.chrono" "java.time.format"
    "java.time.temporal" "java.time.zone" "java.util" "java.util.concurrent"
    "java.util.concurrent.atomic" "java.util.concurrent.locks"
    "java.util.function" "java.util.jar" "java.util.random" "java.util.regex"
    "java.util.spi" "java.util.stream" "java.util.zip"})

(defn- class-simple-name [{:keys [name package]}]
  (subs name (inc (count package))))

(defn- class-route [class-entry]
  (str "/api/java/" (:package class-entry) "/"
       (class-simple-name class-entry) ".html"))

(defn- target-badges [targets]
  (when (and (not= :all targets) (seq targets))
    (for [target (sort targets)]
      [:span.api-target (h target)])))

(defn- jdk-type-name
  "Javadoc writes a nested class as Outer.Inner."
  [type-name]
  (str/replace type-name "$" "."))

(defn- jdk-class-url [{:keys [module package] :as class-entry}]
  (when-let [module (or module
                        (when (contains? java-base-packages package)
                          "java.base"))]
    (str "https://docs.oracle.com/en/java/javase/21/docs/api/"
         module "/" (str/replace package "." "/") "/"
         (jdk-type-name (class-simple-name class-entry)) ".html")))

(defn- declaring-entry
  "The class whose Javadoc page documents a member: javadoc gives an inherited
   member no anchor on the subclass's page."
  [class-entry declaring-class]
  (if (or (nil? declaring-class) (= declaring-class (:name class-entry)))
    class-entry
    (let [package (subs declaring-class 0 (str/last-index-of declaring-class "."))]
      (cond-> {:name declaring-class :package package}
        (= package (:package class-entry)) (assoc :module (:module class-entry))))))

(defn- jdk-params [params varargs]
  (let [params (mapv jdk-type-name params)]
    (str/join "," (cond-> params
                    (and varargs (seq params))
                    (update (dec (count params)) str/replace #"\[\]$" "...")))))

(defn- jdk-member-url [class-entry kind member-name {:keys [params varargs declaring-class]}]
  (when-let [class-url (or (jdk-class-url (declaring-entry class-entry declaring-class))
                           (jdk-class-url class-entry))]
    (str class-url "#"
         (if params
           (str (if (= :constructor kind) "%3Cinit%3E" member-name)
                "(" (jdk-params params varargs) ")")
           (if (= :constructor kind) "constructor.detail" "method.detail")))))

(defn- member-name [class-entry kind member]
  (if (or (= :constructor kind) (= :constructor (:kind member)))
    (class-simple-name class-entry)
    (:name member)))

(defn- coverage-variants [class-entry kind member coverage]
  (let [name (member-name class-entry kind member)
        coverage-name (if (= :constructor kind) (:name class-entry) name)]
    (for [row coverage
          :when (and (= (:name class-entry) (:class row))
                     (= kind (:kind row))
                     (= coverage-name (:name row))
                     (= (boolean (:static? member)) (:static? row))
                     (#{:signature :arity} (:support row)))]
      {:declaring-class (or (:declaring-class row) (:class row))
       :varargs (:varargs row)
       :params (:params row)
       :return (:return row)
       :support (:support row)
       :divergences (:divergences row)})))

(defn- official-members [class-entry kind members coverage]
  (filter #(seq (coverage-variants class-entry kind % coverage)) members))

(defn- official-methods [class-entry coverage]
  (official-members class-entry :method (:methods class-entry) coverage))

(defn- member-variants [class-entry kind member coverage]
  (let [signatures (or (when-not (= :extension kind)
                         (seq (coverage-variants class-entry kind member coverage)))
                       (when-not (and (= :extension kind)
                                      (= :constructor (:kind member)))
                         (seq (:signatures member))))
        name (member-name class-entry kind member)]
    (for [signature (or signatures
                        (for [arity (:arities member)]
                          {:arity arity :support :arity}))]
      (assoc signature
             :kind kind
             :member member
             :name name
             :static? (boolean (:static? member))
             :arity (or (:arity signature) (count (:params signature)))
             :divergences (or (:divergences signature) (:divergences member))))))

(defn- signature-identity [variant]
  (select-keys variant
               [:kind :name :static? :arity :params :return :support :declaring-class]))

(defn- anchor-variants [variants]
  (let [variants (->> variants
                      (sort-by (juxt :name :static? :arity :params :return
                                     #(pr-str (signature-identity %))))
                      (distinct))
        collisions (frequencies (map (juxt :kind :static? :name :arity) variants))
        anchored (for [variant variants]
                   (let [collision-key ((juxt :kind :static? :name :arity) variant)
                         base (str (name (:kind variant)) "-"
                                   (when (:static? variant) "static-")
                                   (anchor-slug (:name variant)) "-" (:arity variant))]
                     (assoc variant :id
                            (if (= 1 (get collisions collision-key))
                              base
                              (str base "-" (short-hash (signature-identity variant)))))))]
    (mapcat (fn [[id entries]]
              (if (= 1 (count entries))
                entries
                (map #(assoc % :id (str id "-" (short-hash %))) entries)))
            (group-by :id anchored))))

(defn- exact-signature [name params]
  (str name "(" (str/join ", " params) ")"))

(defn- variant-content [class-entry {:keys [id kind member name params return support arity] :as variant}]
  (let [exact? (= :signature support)
        extension? (= :extension kind)]
    [:article.api-member {:id id}
     [:h4
      [:code (h (if exact?
                  (exact-signature name params)
                  (str name "/" arity)))]
      [:span.api-marker (get support-labels support (clojure.core/name support))]
      (target-badges (:targets member))]
     (when exact?
       [:p.api-return-type "Return type: " [:code (h (or return "void"))]])
     (when-not exact?
       [:p.api-arities "Supported arities: "
        (str/join ", " (:arities member))])
     (when-not extension?
       (when-let [url (jdk-member-url class-entry kind name variant)]
         [:a.api-jdk-link {:href url :target "_blank" :rel "noopener"}
          "JDK 21 overload details"]))]))

(defn- divergence-content [{:keys [id category behavior jvm jolt note url]}]
  [:div.api-divergence
   [:p (when category [:span.api-marker (h (name category))])
    (when id [:code (h id)])]
   (when behavior [:p "Behavior: " [:code (h behavior)]])
   (when jvm [:p "JVM: " (h jvm)])
   (when jolt [:p "Jolt: " (h jolt)])
   (when note [:p (h note)])
   (when url [:a.api-divergence-link {:href url :target "_blank" :rel "noopener"}
              "Divergence reference"])])

(defn- divergences-content [variants]
  (let [divergences (distinct (mapcat :divergences variants))]
    (when (seq divergences)
      [:div.api-divergences
       [:h4 "Known divergences"]
       (map divergence-content divergences)])))

(defn- callable-group-content [class-entry kind coverage members]
  (let [variants (anchor-variants
                   (mapcat #(member-variants class-entry kind % coverage) members))]
    (for [[member-name variants] (sort-by key (group-by :name variants))
          :let [group-id (str (name kind) "-"
                              (when (:static? (first variants)) "static-")
                              (anchor-slug member-name))]]
      [:section.api-method-group {:id group-id}
       [:h3 [:code (h member-name)]]
       (map #(variant-content class-entry %) variants)
       (divergences-content variants)])))

(defn- fields-content [fields]
  [:ul.api-field-list
   (for [field (sort-by (juxt :name :static?) fields)]
     [:li {:id (str "field-" (when (:static? field) "static-")
                    (anchor-slug (:name field)))}
      [:code (h (:name field))]
      (target-badges (:targets field))])])

(defn class-content [{:keys [support supers] :as class-entry} coverage]
  (let [callable? (= :callable support)
        methods (official-methods class-entry coverage)
        sections (when callable?
                   [[:constructor "Constructors" "constructors"
                     (official-members class-entry :constructor (:constructors class-entry) coverage)]
                    [:fields "Fields" "fields"
                     (official-members class-entry :field (:fields class-entry) coverage)]
                    [:method "Static methods" "static-methods" (filter :static? methods)]
                    [:method "Instance methods" "instance-methods" (remove :static? methods)]])]
    [:div.api-class
     [:p.api-class-support
      [:span.api-marker (if callable? "callable" "type model only")]
      (target-badges (:targets class-entry))]
     (when-let [url (jdk-class-url class-entry)]
       [:p [:a.api-jdk-link {:href url :target "_blank" :rel "noopener"}
            "JDK 21 class documentation"]])
     (when-not callable?
       [:p.api-type-only-note
        "This entry records the Java type hierarchy only; it makes no callable JDK member support claim."])
     (when (and callable? (= :partial (:instance-dispatch class-entry)))
       [:p.api-partial-note partial-dispatch-note])
     (when (seq supers)
       [:section.api-supers {:id "type-hierarchy"}
        [:h2 "Type hierarchy"]
        [:ul (for [super supers] [:li [:code (h super)]])]])
     (when callable?
       (for [[kind title anchor members] sections]
         [:section.api-member-section
          [:h2 {:id anchor} title]
          (if (= :fields kind)
            (fields-content members)
            (callable-group-content class-entry kind coverage members))]))
     (when (and callable? (seq (:extensions class-entry)))
       [:section.api-member-section {:id "jolt-extensions"}
        [:h2 "Jolt extensions"]
        (callable-group-content class-entry :extension coverage (:extensions class-entry))])]))

(defn- java-index-content [packages]
  [:div.api-index
   [:p "Java packages and types represented in this Jolt release."]
   [:p [:a {:href "/api/java/coverage.html"} "Review Java API coverage"]]
   [:ul.api-package-list
    (for [[package classes] packages]
      [:li [:a {:href (str "/api/java/" package "/")}
            [:code (h package)]]
       [:span.api-package-count (str (count classes) " type"
                                     (when-not (= 1 (count classes)) "s"))]])]])

(defn- package-content [package classes]
  [:div.api-index
   [:p "Java types in package " [:code (h package)]]
   [:ul.api-class-list
    (for [class-entry classes]
      [:li
       [:a {:href (class-route class-entry)}
        [:code (h (class-simple-name class-entry))]]
       (when (= :type-only (:support class-entry))
         [:span.api-marker "type model only"])
       (target-badges (:targets class-entry))])]])

(defn- coverage-member-name [row]
  (if (= :field (:kind row))
    (:name row)
    (exact-signature (:name row) (:params row))))

(defn- coverage-row-content [classes-by-name row]
  (let [class-entry (get classes-by-name (:class row))]
    [:tr
     [:td (if class-entry
            [:a {:href (class-route class-entry)} [:code (h (:class row))]]
            [:code (h (:class row))])]
     [:td [:code (h (coverage-member-name row))]]
     [:td (name (:kind row))]
     [:td [:span.api-marker (get support-labels (:support row)
                                   (name (:support row)))]]
     [:td (target-badges (:targets row))]
     [:td (or (:reason row) "")]]))

(defn- coverage-totals [coverage]
  {:total (count coverage)
   :reviewed (count (remove #(= :unreviewed (:review %)) coverage))
   :exact (count (filter #(= :signature (:support %)) coverage))
   :arity (count (filter #(= :arity (:support %)) coverage))
   :unknown (count (filter #(= :unknown (:support %)) coverage))})

(defn- coverage-summary-content [coverage]
  (let [{:keys [total reviewed exact arity unknown]} (coverage-totals coverage)]
    [:section.api-coverage-summary {:id "coverage-summary"}
     [:h2 "Coverage summary"]
     [:dl
      [:dt "Review completion"]
      [:dd (str reviewed " of " total " entries have explicit dispositions")]
      [:dt "Exact support"]
      [:dd (str exact)]
      [:dt "Arity-only support"]
      [:dd (str arity)]
      [:dt "Not verified"]
      [:dd (str unknown)]]]))

(defn- type-only-classes-content [classes]
  (let [classes (sort-by :name (filter #(= :type-only (:support %)) classes))]
    [:section.api-coverage-type-only {:id "coverage-type-only-classes"}
     [:h2 "Type-only classes"]
     [:p "These entries record Java type hierarchies without callable member support claims."]
     (if (seq classes)
       [:ul (for [class-entry classes]
              [:li [:a {:href (class-route class-entry)}
                    [:code (h (:name class-entry))]]])]
       [:p "None recorded."])]))

(defn coverage-content [manifest]
  (let [index (api/index-manifest manifest)
        reviews [:reviewed :candidate :excluded :unreviewed]
        rows-by-review (group-by :review (:coverage manifest))]
    [:div.api-coverage
     [:p "Support and review status for the Java members recorded in this manifest."]
     (coverage-summary-content (:coverage manifest))
     (type-only-classes-content (:classes manifest))
     (for [review reviews
           :let [rows (sort-by (juxt :class :kind :name :static? :params)
                               (get rows-by-review review))]
           :when (seq rows)]
       [:section.api-coverage-group {:id (str "coverage-" (name review))}
        [:h2 (str/capitalize (name review))]
        [:div.table-scroll
         [:table
          [:thead [:tr
                   [:th "Class"] [:th "Member"] [:th "Kind"]
                   [:th "Support"] [:th "Targets"] [:th "Reason"]]]
          [:tbody (map #(coverage-row-content (:classes-by-name index) %) rows)]]]])]))

(defn- landing-content []
  [:div.api-landing
   [:p "Generated documentation for the APIs shipped in this Jolt release."]
   [:section {:id "clojure-api"}
    [:h2 "Clojure API"]
    [:p "Browse public namespaces, vars, signatures, documentation, and source links."]
    [:a {:href "/api/clojure/"} "Browse Clojure namespaces"]]
   [:section {:id "java-api"}
    [:h2 "Java API"]
    [:p "Browse Java packages, type support, member signatures, and review status."]
    [:a {:href "/api/java/"} "Browse Java packages"]]])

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
   {:key "clojure" :title "Clojure namespaces" :url "/api/clojure/"}
   {:key "java" :title "Java packages" :url "/api/java/"}
   {:key "coverage" :title "Java coverage" :url "/api/java/coverage.html"}])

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
        packages (:packages index)
        classes (vals (:classes-by-name index))
        coverage-by-class (:coverage-by-class index)
        revision (get-in manifest [:jolt :revision])
        dynamic-names (into #{} (comp (mapcat :vars) (filter :dynamic) (map :name)) namespaces)]
    (vec
      (concat
        [(page manifest "/api/index.html" "API Reference" "overview"
               (landing-content))
         (page manifest "/api/clojure/index.html" "Clojure Namespaces" "clojure"
               (clojure-index-content namespaces))]
        (for [namespace namespaces]
          (page manifest
                (str "/api/clojure/" (:name namespace) ".html")
                (:name namespace)
                "clojure"
                (namespace-content (assoc namespace :revision revision :dynamic-names dynamic-names))))
        [(page manifest "/api/java/index.html" "Java Packages" "java"
               (java-index-content packages))]
        (for [[package package-classes] packages]
          (page manifest (str "/api/java/" package "/index.html") package "java"
                (package-content package package-classes)))
        (for [class-entry classes]
          (page manifest (class-route class-entry) (:name class-entry) "java"
                (class-content class-entry
                               (get coverage-by-class (:name class-entry) []))))
        [(page manifest "/api/java/coverage.html" "Java API Coverage" "coverage"
               (coverage-content manifest))]))))

(defn- llms-page [manifest url title content]
  {:url url
   :title title
   :content (str "Jolt release: " (get-in manifest [:jolt :version]) "\n\n"
                 "Source revision: `" (get-in manifest [:jolt :revision]) "`\n\n"
                 (str/trim content)
                 "\n")})

(defn- namespace-llms-content [{:keys [doc vars]}]
  (str (when-not (str/blank? doc) (str doc "\n\n"))
       "## Public vars\n\n"
       (str/join
         "\n\n"
         (for [{:keys [name arglists doc]} (sort-by :name vars)]
           (str "### `" name "`\n\n"
                (when (seq arglists)
                  (str (str/join "\n"
                                 (for [arglist arglists]
                                   (str "`" (var-signature name arglist) "`")))
                       "\n\n"))
                (if (str/blank? doc) "No docstring provided" doc))))))

(defn- variant-llms-content [class-entry {:keys [kind name params return support arity] :as variant}]
  (let [exact? (= :signature support)]
    (str "#### `" (if exact?
                    (exact-signature name params)
                    (str name "/" arity)) "`\n\n"
         "Support: " (get support-labels support (clojure.core/name support)) "\n\n"
         (if exact?
           (str "Return type: `" (or return "void") "`")
           (str "Supported arity: " arity))
         (when-not (= :extension kind)
           (when-let [url (jdk-member-url class-entry kind name variant)]
             (str "\n\n[JDK 21 overload details](" url ")"))))))

(defn- divergences-llms-content [variants]
  (let [divergences (distinct (mapcat :divergences variants))]
    (when (seq divergences)
      (str "#### Known divergences\n\n"
           (str/join
             "\n\n"
             (for [{:keys [id category behavior jvm jolt note url]} divergences]
               (str (when id (str "`" id "`"))
                    (when category (str " (" (name category) ")"))
                    (when behavior (str "\n\nBehavior: `" behavior "`"))
                    (when jvm (str "\n\nJVM: " jvm))
                    (when jolt (str "\n\nJolt: " jolt))
                    (when note (str "\n\n" note))
                    (when url (str "\n\n[Divergence reference](" url ")")))))))))

(defn- callable-llms-content [class-entry kind coverage members]
  (let [variants (anchor-variants
                   (mapcat #(member-variants class-entry kind % coverage) members))]
    (if (seq variants)
      (str/join
        "\n\n"
        (for [[member-name member-variants] (sort-by key (group-by :name variants))]
          (str "### `" member-name "`\n\n"
               (str/join "\n\n" (map #(variant-llms-content class-entry %) member-variants))
               (when-let [divergences (divergences-llms-content member-variants)]
                 (str "\n\n" divergences)))))
      "None recorded.")))

(defn- fields-llms-content [fields]
  (if (seq fields)
    (str/join "\n"
              (for [field (sort-by (juxt :name :static?) fields)]
                (str "- `" (:name field) "`")))
    "None recorded."))

(defn- class-llms-content [class-entry coverage]
  (let [callable? (= :callable (:support class-entry))
        methods (official-methods class-entry coverage)
        sections [[:constructor "Constructors"
                   (official-members class-entry :constructor (:constructors class-entry) coverage)]
                  [:fields "Fields"
                   (official-members class-entry :field (:fields class-entry) coverage)]
                  [:method "Static methods" (filter :static? methods)]
                  [:method "Instance methods" (remove :static? methods)]]]
    (str "Support: " (if callable? "callable" "type model only") "\n\n"
         (when-let [url (jdk-class-url class-entry)]
           (str "[JDK 21 class documentation](" url ")\n\n"))
         (when-not callable?
           "This entry records the Java type hierarchy only; it makes no callable JDK member support claim.\n\n")
         (when (and callable? (= :partial (:instance-dispatch class-entry)))
           (str partial-dispatch-note "\n\n"))
         (when (seq (:supers class-entry))
           (str "## Type hierarchy\n\n"
                (str/join "\n" (for [super (:supers class-entry)]
                                 (str "- `" super "`")))
                "\n\n"))
         (when callable?
           (str/join
             "\n\n"
             (for [[kind title members] sections]
               (str "## " title "\n\n"
                    (if (= :fields kind)
                      (fields-llms-content members)
                      (callable-llms-content class-entry kind coverage members))))))
         (when (and callable? (seq (:extensions class-entry)))
           (str "\n\n## Jolt extensions\n\n"
                (callable-llms-content class-entry :extension coverage
                                       (:extensions class-entry)))))))

(defn- coverage-llms-content [manifest]
  (let [rows-by-review (group-by :review (:coverage manifest))
        {:keys [total reviewed exact arity unknown]} (coverage-totals (:coverage manifest))
        type-only (sort-by :name (filter #(= :type-only (:support %)) (:classes manifest)))]
    (str "Support and review status for the Java members recorded in this manifest.\n\n"
         "## Coverage summary\n\n"
         "Review completion: " reviewed " of " total " entries have explicit dispositions.\n\n"
         "Exact support: " exact "\n\n"
         "Arity-only support: " arity "\n\n"
         "Not verified: " unknown "\n\n"
         "## Type-only classes\n\n"
         "These entries record Java type hierarchies without callable member support claims.\n\n"
         (if (seq type-only)
           (str/join "\n" (for [class-entry type-only]
                            (str "- [`" (:name class-entry) "`](" (class-route class-entry) ")")))
           "None recorded.")
         "\n\n"
         (str/join
           "\n\n"
           (for [review [:reviewed :candidate :excluded :unreviewed]
                 :let [rows (sort-by (juxt :class :kind :name :static? :params)
                                     (get rows-by-review review))]
                 :when (seq rows)]
             (str "## " (str/capitalize (name review)) "\n\n"
                  (str/join
                    "\n"
                    (for [row rows]
                      (str "- `" (:class row) " " (coverage-member-name row) "` — "
                           (get support-labels (:support row))
                           (when-not (str/blank? (:reason row))
                             (str ": " (:reason row))))))))))))

(defn llms-pages [manifest]
  (let [index (api/index-manifest manifest)
        namespaces (vals (:namespaces-by-name index))
        packages (:packages index)
        classes (vals (:classes-by-name index))
        coverage-by-class (:coverage-by-class index)]
    (vec
      (concat
        [(llms-page manifest "/api/index.html" "API Reference"
                    "Generated documentation for the APIs shipped in this Jolt release.\n\n- [Clojure namespaces](/api/clojure/)\n- [Java packages](/api/java/)\n- [Java coverage](/api/java/coverage.html)")
         (llms-page manifest "/api/clojure/index.html" "Clojure Namespaces"
                    (str/join "\n" (for [namespace namespaces]
                                     (str "- [`" (:name namespace) "`](/api/clojure/"
                                          (:name namespace) ".html)"))))]
        (for [namespace namespaces]
          (llms-page manifest (str "/api/clojure/" (:name namespace) ".html")
                     (:name namespace) (namespace-llms-content namespace)))
        [(llms-page manifest "/api/java/index.html" "Java Packages"
                    (str "[Review Java API coverage](/api/java/coverage.html)\n\n"
                         (str/join "\n" (for [[package package-classes] packages]
                                          (str "- [`" package "`](/api/java/" package "/) — "
                                               (count package-classes) " types")))))]
        (for [[package package-classes] packages]
          (llms-page manifest (str "/api/java/" package "/index.html") package
                     (str/join "\n" (for [class-entry package-classes]
                                      (str "- [`" (class-simple-name class-entry) "`]("
                                           (class-route class-entry) ")")))))
        (for [class-entry classes]
          (llms-page manifest (class-route class-entry) (:name class-entry)
                     (class-llms-content class-entry
                                         (get coverage-by-class (:name class-entry) []))))
        [(llms-page manifest "/api/java/coverage.html" "Java API Coverage"
                    (coverage-llms-content manifest))]))))
