(ns nido.ui.components.control
  "The dashboard's house controls: one function per kind of control, and the one rule that
   styles each.

   HIDES how each kind of control is drawn — its element, its class, its variants and the rule
   that styles it. The kinds are the button (default, primary, danger), the quiet button and its
   icon-only form, the link drawn as a button, the selectable choice card, the sunken text input,
   textarea and select at one size, the compact dropdown for chrome, the labelled field, the form section with its heading, the
   meter that shows a fraction, the sparkline that draws a series, the tabs that link a page's
   views, the stat that shows one key figure, the steps that show a sequence and where it stands,
   the chart that draws readings over time with marks, the figure that shows one measured number
   and whether it is whole, partial or unavailable, the words that say when an old value was taken
   and that renewing it failed, and the hidden and file inputs.

   This is the only namespace that writes a button, input, textarea, select or meter element in
   the dashboard's markup; pages and blocks call these functions and own only the layout of the
   regions they compose. Each function takes the caller's own attributes — data-bind,
   data-on:*, placeholder, title, aria-* — and passes them through. A caller's `:class` is a
   layout hook, appended after the control's own: a rule elsewhere may place a control by it
   (margin, flex, width, position) but never restyle it, which `nido.ui.controls-test` holds.

   The rules are `css`, handed on by `nido.ui.stylesheet` beside its own, so they reach the one
   assembled stylesheet like every other rule nido emits."
  (:require [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; Attributes

(defn- classes
  "The control's own classes, then the caller's layout hook."
  [own hook]
  (str/join " " (remove str/blank? (cons own (if (sequential? hook) hook [hook])))))

(defn- with-class
  [attrs own]
  (assoc attrs :class (classes own (:class attrs))))

(def ^:private emphasis-class
  {:default "btn" :primary "btn btn-primary" :danger "btn btn-danger"})

(defn- emphasis-of
  "A button's emphasis, one of `emphasis-class`'s keys. Anything else is a caller's mistake,
   refused rather than drawn as the default."
  [e]
  (let [e (or e :default)]
    (when-not (contains? emphasis-class e)
      (throw (ex-info (str "a button's emphasis is one of :default, :primary or :danger, not " e)
                      {:emphasis e})))
    e))

;; ---------------------------------------------------------------------------
;; Buttons

(defn ^{:malli/schema [:=> [:cat :map [:* :any]] :any]}
  button
  "A button over the caller's `attrs` and its `content`. `:emphasis` is :default, :primary — the
   one action a decision recommends — or :danger, an action that destroys or stops something."
  [{:keys [emphasis] :as attrs} & content]
  (into [:button (merge {:type "button"}
                        (with-class (dissoc attrs :emphasis) (emphasis-class (emphasis-of emphasis))))]
        content))

(defn ^{:malli/schema [:=> [:cat :map [:* :any]] :any]}
  link-button
  "A link drawn as a button: navigation that sits among actions. `attrs` carry its `:href`, and
   `:emphasis` as `button` takes it."
  [{:keys [emphasis] :as attrs} & content]
  (into [:a (with-class (dissoc attrs :emphasis) (emphasis-class (emphasis-of emphasis)))]
        content))

(defn ^{:malli/schema [:=> [:cat :map [:* :any]] :any]}
  quiet-button
  "A borderless button: a control that sits in chrome rather than among a decision's actions —
   a toggle, a tool, a row that opens. On while its `aria-pressed` is true (or `aria-current`
   names it), which the caller sets or binds."
  [attrs & content]
  (into [:button (merge {:type "button"} (with-class attrs "qbtn"))] content))

(defn ^{:malli/schema [:=> [:cat :map [:* :any]] :any]}
  icon-button
  "A quiet button showing only an icon or a glyph. `:label` is required: it is the button's
   accessible name, and its title unless the caller gives one. An icon-only button with no
   label is refused, since nothing would say what it does."
  [{:keys [label] :as attrs} & content]
  (when (str/blank? (str label))
    (throw (ex-info "an icon button needs a :label, its accessible name" {:attrs attrs})))
  (into [:button (merge {:type "button" :title label}
                        (with-class (dissoc attrs :label) "qbtn qbtn-icon")
                        {:aria-label label})]
        content))

(defn ^{:malli/schema [:=> [:cat :map [:* :any]] :any]}
  choice
  "A selectable option card. `:primary?` draws it as the recommended answer; `:chosen`, a page
   expression, marks it chosen while true; `:static?` draws it with no control at all — an
   option that cannot be acted on now. Its `content` is the option's own words."
  [{:keys [primary? chosen static?] :as attrs} & content]
  (let [attrs (dissoc attrs :primary? :chosen :static?)
        own   (str "choice" (when primary? " primary") (when static? " static"))]
    (if static?
      (into [:div (with-class (dissoc attrs "data-on:click") own)] content)
      (into [:button (cond-> (merge {:type "button"} (with-class attrs own))
                       chosen (assoc "data-class:chosen" chosen "data-attr:aria-pressed" chosen))]
            content))))

;; ---------------------------------------------------------------------------
;; Fields

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  text-input
  "A one-line text field, in the house sunken look at the house size. Its width is the layout's."
  [attrs]
  [:input (merge {:type "text"} (with-class attrs "field"))])

(defn ^{:malli/schema [:=> [:cat :map [:* :any]] :any]}
  textarea
  "A multi-line text field, in the same look and size as `text-input`; `content` is its
   initial text."
  [attrs & content]
  (into [:textarea (with-class attrs "field")] content))

(defn ^{:malli/schema [:=> [:cat :map [:sequential :any]] :any]}
  select
  "A choice among fixed values, in the same look and size as `text-input`. Each of `options` is
   a value, or `[value label]`."
  [attrs options]
  (into [:select (with-class attrs "field")]
        (for [o options
              :let [[v l] (if (sequential? o) o [o o])]]
          [:option {:value (str v)} (str l)])))

(defn ^{:malli/schema [:=> [:cat :map [:sequential :any]] :any]}
  dropdown
  "A compact choice among fixed values, for chrome — a bar, a header, beside an action — where a
   full-width field would take the row. As wide as its longest option, in the button's size,
   with a chevron saying it opens. Each of `options` is a value, or `[value label]`."
  [attrs options]
  (into [:select (with-class attrs "dropdown")]
        (for [o options
              :let [[v l] (if (sequential? o) o [o o])]]
          [:option {:value (str v)} (str l)])))

(defn ^{:malli/schema [:=> [:cat :any :any] :any]}
  labelled
  "A field with its label above it; clicking the label focuses the field."
  [label control]
  [:label.labelled [:span.labelled-l label] control])

(defn ^{:malli/schema [:=> [:cat :any [:* :any]] :any]}
  form-section
  "A small form: its heading, then its fields and actions in a column."
  [heading & content]
  (into [:section.form-section [:h3.form-section-h heading]] content))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  meter
  "A fraction, as a bar: `:value` between 0 and 1, `:over?` when it passes what it is measured
   against, which draws it in the warning colour. The value is the element's own, so the bar
   needs no style computed into the markup."
  [{:keys [value over?] :as attrs}]
  (let [v (max 0.0 (min 1.0 (double (or value 0))))]
    [:meter (merge (with-class (dissoc attrs :value :over?) (str "meter" (when over? " over")))
                   {:min "0" :max "1" :value (format "%.3f" v)})]))

(def ^:private sparkline-w 120)
(def ^:private sparkline-h 24)
(def ^:private sparkline-pad 2)

(defn- sparkline-points
  "Each of `values` as an x,y pair across the sparkline's box: evenly spaced left to right, the
   largest at the top and the smallest at the bottom, a flat series along the middle."
  [values]
  (let [n    (count values)
        lo   (apply min values)
        hi   (apply max values)
        span (- hi lo)
        inner (- sparkline-h (* 2 sparkline-pad))]
    (map-indexed
     (fn [i v]
       [(if (= 1 n)
          (/ sparkline-w 2.0)
          (+ sparkline-pad (* i (/ (double (- sparkline-w (* 2 sparkline-pad))) (dec n)))))
        (if (zero? span)
          (/ sparkline-h 2.0)
          (+ sparkline-pad (* inner (- 1.0 (/ (double (- v lo)) span)))))])
     values)))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  sparkline
  "A series of non-negative numbers as a line, oldest at the left: `:values` the readings, and
   `:label` what they are, which with the readings is the figure's accessible name. The points
   are computed into the SVG's own geometry, so the figure needs no style; its stroke is the
   rule's. An empty series draws nothing."
  [{:keys [values label] :as attrs}]
  (let [vs (vec (map #(max 0 %) values))]
    (when (seq vs)
      (let [pts  (sparkline-points vs)
            fmt  #(String/format java.util.Locale/ROOT "%.1f" (object-array [(double %)]))
            [lx ly] (last pts)]
        [:svg (merge (with-class (dissoc attrs :values :label) "sparkline")
                     {:viewBox (str "0 0 " sparkline-w " " sparkline-h)
                      :width (str sparkline-w) :height (str sparkline-h)
                      :role "img"
                      :aria-label (str (when-not (str/blank? (str label)) (str label ": "))
                                       (str/join ", " vs))})
         (when (> (count pts) 1)
           [:polyline {:class "sparkline-line" :fill "none"
                       :points (str/join " " (map (fn [[x y]] (str (fmt x) "," (fmt y))) pts))}])
         [:circle {:class "sparkline-end" :cx (fmt lx) :cy (fmt ly) :r "2"}]]))))

(defn ^{:malli/schema [:=> [:cat :map [:sequential :any]] :any]}
  tabs
  "A row of tabs, each a link to its view; the current one marked as the page's current, so a tab
   is kept by the URL and never by state a poll could reset. Each of `items` is {:label :href
   :current?}."
  [attrs items]
  (into [:nav (merge {:aria-label "views"} (with-class attrs "tabs"))]
        (for [{:keys [label href current?]} items]
          [:a (cond-> {:class (str "tab" (when current? " tab-current")) :href href}
                current? (assoc :aria-current "page"))
           label])))

(defn- signed
  "`n` as a signed figure: +3, −2, ±0."
  [n]
  (cond (pos? n) (str "+" n) (neg? n) (str "−" (- n)) :else "±0"))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  stat
  "One key figure: its `:value`, its `:label` beneath, and optional `:changes` beside it — each
   {:delta n :label s}, a rise or a fall marked in the hue `:good` says is good (:down, the
   default, when a falling figure is progress; :up when a rising one is). A `:value` that is a
   string is shown as it is: a figure that cannot be given says so in words."
  [{:keys [value label changes good] :as attrs}]
  (let [good (or good :down)]
    [:div (with-class (dissoc attrs :value :label :changes :good) "stat")
     [:span.stat-v (str value)]
     [:span.stat-l label]
     (for [{:keys [delta label]} changes :when (some? delta)]
       [:span {:class (str "stat-d "
                           (cond (zero? delta) "stat-flat"
                                 (= (pos? delta) (= :up good)) "stat-good"
                                 :else "stat-bad"))}
        (signed delta) (when label (str " " label))])]))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  figure
  "One measured number in a line or a table cell, saying whether its source measured it whole:
   `:text` the number as written, `:state` :measured (the default), :partial — the number, marked,
   with `:why` its source missed part — or :unavailable — no number, a dash, with `:why` there is
   no source. The reason is the figure's title and part of its accessible name, so a partial or
   missing figure never reads as a whole one, nor a missing one as zero."
  [{:keys [text state why] :as attrs}]
  (let [state (or state :measured)
        attrs (dissoc attrs :text :state :why)]
    (case state
      :measured [:span (with-class attrs "figure") text]
      :partial [:span (merge (with-class attrs "figure figure-partial")
                             {:title (str "partial: " why) :aria-label (str text ", partial: " why)})
                text [:span.figure-mark {:aria-hidden "true"} "≈"]]
      :unavailable [:span (merge (with-class attrs "figure figure-unavailable")
                                 {:title (str "unavailable: " why) :aria-label (str "unavailable: " why)})
                    "—"])))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  as-of
  "When a value shown was taken, said only where a reader must know: \"as of 14:02:10\" — with its
   day when that is not today — where it is `:old?`, and \"last refresh failed\", with why as its
   title, where the newest attempt to take it again did (`:failed`, the reason). `:at` is epoch ms,
   nil where no value was ever taken. Nil where there is nothing to say."
  [{:keys [at old? failed]}]
  (let [zone (java.time.ZoneId/systemDefault)
        taken (when at (java.time.LocalDateTime/ofInstant (java.time.Instant/ofEpochMilli at) zone))
        words (when (and taken (or old? failed))
                (str "as of "
                     (.format taken (java.time.format.DateTimeFormatter/ofPattern
                                     (if (= (.toLocalDate taken) (java.time.LocalDate/now zone))
                                       "HH:mm:ss"
                                       "d MMM HH:mm:ss")
                                     java.util.Locale/ENGLISH))))]
    (when (or words failed)
      [:span.as-of words
       (when (and words failed) " · ")
       (when failed
         [:span.as-of-failed {:title failed :aria-label (str "last refresh failed: " failed)}
          "last refresh failed"])])))

(def ^:private step-glyph {:done "✓" :current "●" :ahead "○"})

(defn ^{:malli/schema [:=> [:cat :map [:sequential :any]] :any]}
  steps
  "A sequence of steps in a row, each done, current or ahead, the current one named to assistive
   technology as the current step. Each of `items` is {:label :state :title?}, :state one of
   :done, :current, :ahead."
  [attrs items]
  (into [:ol (with-class attrs "steps")]
        (for [{:keys [label state title]} items]
          [:li (cond-> {:class (str "step step-" (name state))}
                 (= :current state) (assoc :aria-current "step")
                 title (assoc :title title))
           [:span.step-g (step-glyph state)] label])))

(def ^:private chart-w 480)
(def ^:private chart-h 140)
(def ^:private chart-pad 8)

(defn- fmt1 [x] (String/format java.util.Locale/ROOT "%.1f" (object-array [(double x)])))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  chart
  "A series of readings over time as a line, with labelled marks at given times — a landing, a
   change of recipe — and breaks where the series restarts: its points computed into the SVG's own
   geometry, no style attribute, and the readings and marks in its accessible name.

   `:series` is the main reading, one line per segment — [{:label s :points [[x y] …] :step? b} …],
   x a time as a number, each segment drawn apart so a restart breaks the line; a segment whose
   points are changes, each value holding until the next (`:step? true`), is drawn as horizontal
   steps, never as a slope between them, while samples are joined straight; `:marks` are
   [{:x x :label s}], each a vertical rule titled by its label; `:second` is an optional series
   {:label s :points [[x y-or-nil] …]} drawn on its own scale across every segment, a nil y a gap
   marked as not reported at the foot, never a point at zero; `:label` names the figure."
  [{:keys [series marks label] s2 :second :as attrs}]
  (let [pts   (mapcat :points series)
        xs    (concat (map first pts) (map :x marks) (map first (:points s2)))]
    (when (seq pts)
      (let [x0 (apply min xs) x1 (apply max xs)
            ymax (max 1 (apply max (map second pts)))
            y2s  (keep second (:points s2))
            y2max (max 1 (if (seq y2s) (apply max y2s) 1))
            inner-w (- chart-w (* 2 chart-pad)) inner-h (- chart-h (* 2 chart-pad))
            sx #(if (= x0 x1) (/ chart-w 2.0) (+ chart-pad (* inner-w (/ (double (- % x0)) (- x1 x0)))))
            sy (fn [y top] (+ chart-pad (* inner-h (- 1.0 (/ (double y) top)))))
            line (fn [cls ps top]
                   (if (= 1 (count ps))
                     (let [[x y] (first ps)] [:circle {:class (str cls "-pt") :cx (fmt1 (sx x)) :cy (fmt1 (sy y top)) :r "2.5"}])
                     [:polyline {:class cls :fill "none"
                                 :points (str/join " " (map (fn [[x y]] (str (fmt1 (sx x)) "," (fmt1 (sy y top)))) ps))}]))
            stepped (fn [ps] (concat (mapcat (fn [[[xa ya] [xb _]]] [[xa ya] [xb ya]]) (partition 2 1 ps))
                                     [(last ps)]))
            runs (fn [ps] (remove #(nil? (second (first %))) (partition-by #(nil? (second %)) ps)))
            aname (str (when-not (str/blank? (str label)) (str label ": "))
                      (str/join "; " (for [{l :label ps :points} series]
                                       (str l " " (str/join ", " (map second ps)))))
                      (when (seq marks) (str "; marks: " (str/join ", " (map :label marks))))
                      (when s2
                        (str "; " (:label s2) " "
                             (str/join ", " (map #(if (nil? (second %)) "not reported" (second %)) (:points s2))))))]
        [:svg (merge (with-class (dissoc attrs :series :marks :second :label) "chart")
                     {:viewBox (str "0 0 " chart-w " " chart-h) :role "img" :aria-label aname})
         [:line {:class "chart-axis" :x1 (str chart-pad) :x2 (str (- chart-w chart-pad))
                 :y1 (str (- chart-h chart-pad)) :y2 (str (- chart-h chart-pad))}]
         (for [{:keys [x] l :label} marks]
           [:line {:class "chart-mark" :x1 (fmt1 (sx x)) :x2 (fmt1 (sx x))
                   :y1 (str chart-pad) :y2 (str (- chart-h chart-pad))}
            [:title l]])
         (for [{ps :points l :label step? :step?} series :when (seq ps)]
           [:g [:title l] (line "chart-line" (if step? (stepped ps) ps) ymax)])
         (when s2
           (list
            (for [r (runs (:points s2))] (line "chart-line2" r y2max))
            (for [[x y] (:points s2) :when (nil? y)]
              [:rect {:class "chart-gap" :x (fmt1 (- (sx x) 3)) :y (str (- chart-h chart-pad 6))
                      :width "6" :height "6"}
               [:title (str (:label s2) " not reported")]])))]))))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  hidden-input
  "A value the page's script writes and a bound signal reads: never shown."
  [attrs]
  [:input (merge attrs {:type "hidden"})])

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  file-input
  "The file picker a visible control opens: hidden, out of the tab order, and named to no
   assistive reader, since the control that opens it is what the person uses."
  [attrs]
  [:input (merge attrs {:type "file" :hidden true :aria-hidden "true" :tabindex "-1"})])

;; ---------------------------------------------------------------------------
;; The rules

(def ^{:malli/schema :string}
  css
  "The one rule set that styles every control above. Handed to the library by
   `nido.ui.stylesheet`, beside its own rules."
  "        .btn { background:var(--control-bg); color:var(--text); border:1px solid var(--control-bg-hover);
               padding:var(--space-4) var(--space-10); border-radius:var(--radius-3); font-size:var(--fs-xs);
               cursor:pointer; font-family:inherit; line-height:1.5; }
        .btn:hover { background:var(--control-bg-hover); text-decoration:none; }
        .btn-primary { background:var(--accent-bg); border-color:var(--accent-border); color:var(--accent-strong); }
        .btn-primary:hover { background:var(--accent-border); }
        .btn-danger { background:var(--failed-bg); border-color:var(--failed-border); color:var(--failed-strong); }
        .btn-danger:hover { background:var(--failed-border); }
        a.btn { display:inline-block; }
        .btn:disabled, .qbtn:disabled { opacity:.5; cursor:default; }
        .qbtn { display:inline-flex; align-items:center; gap:var(--space-5); background:none;
                border:1px solid transparent; border-radius:var(--radius-4); color:var(--text-muted);
                font:inherit; font-size:var(--fs-xs); padding:var(--space-3) var(--space-7); cursor:pointer; }
        .qbtn:hover { color:var(--text-strong); background:var(--surface-hover); }
        .qbtn[aria-pressed=\"true\"], .qbtn[aria-current=\"step\"] { background:var(--accent-bg);
                border-color:var(--accent-border); color:var(--accent-strong); }
        .qbtn-icon { justify-content:center; width:26px; height:26px; padding:0; font-size:var(--fs-sm); line-height:1; }
        .qbtn-icon svg { width:15px; height:15px; }
        .choice { display:block; width:100%; max-width:var(--measure); text-align:left; font:inherit;
                  color:var(--text); background:var(--surface); border:1px solid var(--border);
                  border-radius:var(--radius-6); padding:var(--space-9) var(--space-12); cursor:pointer; }
        .choice:hover { background:var(--surface-hover); }
        .choice.primary { background:var(--accent-bg); border-color:var(--accent-border); }
        .choice.chosen { background:var(--recommended-bg); border-color:var(--recommended); }
        .choice.static, .choice.static:hover { cursor:default; background:var(--surface); }
        .field { display:block; width:100%; background:var(--surface-sunken); color:var(--text-strong);
                 border:1px solid var(--border); border-radius:var(--radius-4); font:inherit;
                 font-size:var(--fs-sm); padding:var(--space-6) var(--space-9); }
        .field::placeholder { color:var(--text-muted); }
        .field:focus { outline:none; border-color:var(--accent-border); }
        textarea.field { resize:vertical; min-height:62px; }
        .dropdown { appearance:none; display:inline-block; width:auto; max-width:100%; flex:none;
                    background-color:var(--control-bg); color:var(--text); border:1px solid var(--control-bg-hover);
                    border-radius:var(--radius-3); font:inherit; font-size:var(--fs-xs); line-height:1.5;
                    padding:var(--space-4) var(--space-18) var(--space-4) var(--space-8); cursor:pointer;
                    background-image:linear-gradient(45deg, transparent 50%, var(--text-muted) 50%),
                                     linear-gradient(135deg, var(--text-muted) 50%, transparent 50%);
                    background-position:calc(100% - 12px) 55%, calc(100% - 8px) 55%;
                    background-size:4px 4px; background-repeat:no-repeat; }
        .dropdown:hover { background-color:var(--control-bg-hover); }
        .dropdown:focus { outline:none; border-color:var(--accent-border); }
        .dropdown option { background:var(--surface-sunken); color:var(--text-strong); }
        .labelled { display:flex; flex-direction:column; gap:var(--space-4); }
        .labelled-l { color:var(--text-muted); font-size:var(--fs-xs); }
        .form-section { display:flex; flex-direction:column; gap:var(--space-6); }
        .form-section-h { margin:0; color:var(--text-strong); font-size:var(--fs-xs); font-weight:normal;
                          text-transform:uppercase; letter-spacing:0.04em; }
        .meter { display:block; width:100%; height:4px; border:none; border-radius:var(--radius-2);
                 background:var(--border); appearance:none; overflow:hidden; }
        .meter::-webkit-meter-bar { background:var(--border); border:none; border-radius:var(--radius-2); height:4px; }
        .meter::-webkit-meter-optimum-value, .meter::-webkit-meter-suboptimum-value,
        .meter::-webkit-meter-even-less-good-value { background:var(--ok); }
        .meter::-moz-meter-bar { background:var(--ok); }
        .meter.over::-webkit-meter-optimum-value, .meter.over::-webkit-meter-suboptimum-value,
        .meter.over::-webkit-meter-even-less-good-value { background:var(--warning); }
        .meter.over::-moz-meter-bar { background:var(--warning); }
        .sparkline { display:inline-block; vertical-align:middle; overflow:visible; }
        .sparkline-line { stroke:var(--working); stroke-width:1.5; stroke-linejoin:round; stroke-linecap:round; }
        .sparkline-end { fill:var(--working); }
        .tabs { display:flex; gap:var(--space-18); border-bottom:1px solid var(--border); }
        .tab { color:var(--text-muted); text-decoration:none; padding:0 0 var(--space-4); }
        .tab:hover { color:var(--text-strong); text-decoration:none; }
        .tab-current { color:var(--text-strong); border-bottom:2px solid var(--text-strong); }
        .stat { display:inline-flex; flex-direction:column; gap:var(--space-2); min-width:84px; }
        .stat-v { font-size:var(--fs-lg); color:var(--text-strong); line-height:1.2; }
        .stat-l { font-size:var(--fs-xs); color:var(--text-muted); }
        .stat-d { font-size:var(--fs-xs); }
        .stat-good { color:var(--ok); } .stat-bad { color:var(--warning); } .stat-flat { color:var(--text-muted); }
        .steps { display:flex; flex-wrap:wrap; gap:var(--space-4) var(--space-14); list-style:none; margin:0; padding:0;
                 font-size:var(--fs-xs); }
        .step { display:inline-flex; gap:var(--space-4); align-items:center; color:var(--text-muted); }
        .step-done { color:var(--ok); }
        .step-current { color:var(--accent-strong); font-weight:600; }
        .step-ahead { color:var(--text-muted); }
        .step-g { font-size:var(--fs-xs); }
        .chart { display:block; width:100%; max-width:var(--measure); height:auto; overflow:visible; }
        .chart-axis { stroke:var(--border); stroke-width:1; }
        .chart-mark { stroke:var(--text-faint); stroke-width:1; stroke-dasharray:3 3; }
        .chart-line { stroke:var(--working); stroke-width:1.75; stroke-linejoin:round; stroke-linecap:round; }
        .chart-line-pt { fill:var(--working); }
        .chart-line2 { stroke:var(--accent-strong); stroke-width:1.25; stroke-dasharray:4 2; }
        .chart-line2-pt { fill:var(--accent-strong); }
        .chart-gap { fill:none; stroke:var(--text-faint); stroke-width:1; }
        .figure { font-variant-numeric:tabular-nums; color:var(--text); white-space:nowrap; }
        .figure-partial { color:var(--warning); cursor:help; }
        .figure-mark { font-size:var(--fs-xs); margin-left:var(--space-2); }
        .figure-unavailable { color:var(--text-faint); cursor:help; }
        .as-of { font-size:var(--fs-xs); color:var(--text-muted); font-variant-numeric:tabular-nums; }
        .as-of-failed { color:var(--warning); cursor:help; }
")
