(ns propolis.core.lifecycle-test
  "Trifectas over propolis.core.lifecycle: every public fn gets a golden over its
  WHOLE finite domain, a schema-derived property, and mutants. Plus exhaustive
  table tests: totality, terminal stays terminal, and the documented
  bijections round-trip."
  (:require [clojure.set :as set]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.properties :as prop]
            [hive-schemas.test :refer [deftrifecta-from-schema input-gen]]
            [hive-test.mutation :refer [deftest-mutations]]
            [hive-test.trifecta :refer [deftrifecta]]
            [malli.core :as m]
            [propolis.core.lifecycle :as life]))

(defn- domain-cases [xs] (into (sorted-map) (map (fn [x] [(str x) x])) xs))

(def any-state
  "Every value a caller may hand a predicate: the eight work states, plus things
  that are not work states at all."
  (into life/work-states [nil :queued "TASK_STATE_WORKING" :bogus]))

;; ---------------------------------------------------------------------------
;; Predicates

(defn- pred-trifecta-cases [] (domain-cases any-state))

(deftrifecta terminal life/terminal?
  {:golden-path "test/golden/lifecycle/terminal.edn"
   :cases (pred-trifecta-cases)
   :gen (input-gen life/WorkState) :pred boolean?
   :mutations [["always-false" (constantly false)]
               ["always-true" (constantly true)]
               ["not-rejected" #(contains? #{:completed :failed :canceled} %)]
               ["interrupted-is-terminal" #(contains? (conj life/terminal-states :input-required) %)]]})

(deftrifecta interrupted life/interrupted?
  {:golden-path "test/golden/lifecycle/interrupted.edn"
   :cases (pred-trifecta-cases)
   :gen (input-gen life/WorkState) :pred boolean?
   :mutations [["always-false" (constantly false)]
               ["only-input" #(= :input-required %)]
               ["only-auth" #(= :auth-required %)]]})

(deftrifecta active life/active?
  {:golden-path "test/golden/lifecycle/active.edn"
   :cases (pred-trifecta-cases)
   :gen (input-gen life/WorkState) :pred boolean?
   :mutations [["always-false" (constantly false)]
               ["only-working" #(= :working %)]
               ["only-submitted" #(= :submitted %)]]})

(deftrifecta accepts-input life/accepts-input?
  {:golden-path "test/golden/lifecycle/accepts-input.edn"
   :cases (pred-trifecta-cases)
   :gen (input-gen life/WorkState) :pred boolean?
   :mutations [["not-terminal-only" #(not (life/terminal? %))]
               ["active-only" life/active?]
               ["always-true" (constantly true)]]})

(deftest cancelable-is-accepts-input
  (is (= (map life/accepts-input? any-state) (map life/cancelable? any-state))))

(deftest the-partition
  (testing "terminal, interrupted and active partition WorkState"
    (is (= (set life/work-states) (set/union life/terminal-states life/interrupted-states life/active-states)))
    (is (empty? (set/intersection life/terminal-states life/interrupted-states)))
    (is (empty? (set/intersection life/terminal-states life/active-states)))
    (is (empty? (set/intersection life/interrupted-states life/active-states))))
  (is (= [:submitted :working :input-required :auth-required :completed :failed :canceled :rejected]
         life/work-states) "lifecycle order")
  (is (= #{:input-required :auth-required} life/interrupted-states))
  (is (= #{:submitted :working} life/active-states))
  (doseq [s life/work-states]
    (is (= 1 (count (filter #(% s) [life/terminal? life/interrupted? life/active?]))) (str s))))

(defspec predicates-are-total-over-work-state 100
  (prop/for-all [s (input-gen life/WorkState)]
    (= 1 (count (filter #(% s) [life/terminal? life/interrupted? life/active?])))))

;; ---------------------------------------------------------------------------
;; Tables: exhaustive

(deftest vocabularies-are-the-specs
  (is (= ["TASK_STATE_UNSPECIFIED" "TASK_STATE_SUBMITTED" "TASK_STATE_WORKING"
          "TASK_STATE_COMPLETED" "TASK_STATE_FAILED" "TASK_STATE_CANCELED"
          "TASK_STATE_INPUT_REQUIRED" "TASK_STATE_REJECTED" "TASK_STATE_AUTH_REQUIRED"]
         life/a2a-task-states) "a2a.proto lf.a2a.v1.TaskState, proto order")
  (is (= ["end_turn" "max_tokens" "max_turn_requests" "refusal" "cancelled"] life/acp-stop-reasons))
  (is (= [:queued :running :succeeded :failed :cancelled] life/run-states))
  (doseq [[enum xs] [[life/WorkState life/work-states] [life/TaskState life/a2a-task-states]
                     [life/StopReason life/acp-stop-reasons] [life/RunState life/run-states]]]
    (is (= xs (m/children (m/schema enum))))))

(deftest tables-are-total-on-their-domains
  (is (= (set life/a2a-task-states) (set (keys life/task-state->work-state))) "every TaskState has a row")
  (is (= (set life/acp-stop-reasons) (set (keys life/stop-reason->work-state))))
  (is (= (set life/run-states) (set (keys life/run-state->work-state))))
  (is (= (set life/work-states) (set (keys life/work-state->run-state))))
  (is (= (set life/work-states) (set (keys life/work-state->task-state))))
  (is (= (set/union life/terminal-states life/interrupted-states) (set (keys life/work-state->stop-reason)))
      "a StopReason for every terminal or interrupted state, none for active work"))

(deftest the-tables
  (is (= {"TASK_STATE_UNSPECIFIED" nil "TASK_STATE_SUBMITTED" :submitted "TASK_STATE_WORKING" :working
          "TASK_STATE_COMPLETED" :completed "TASK_STATE_FAILED" :failed "TASK_STATE_CANCELED" :canceled
          "TASK_STATE_INPUT_REQUIRED" :input-required "TASK_STATE_REJECTED" :rejected
          "TASK_STATE_AUTH_REQUIRED" :auth-required}
         life/task-state->work-state))
  (is (= {"end_turn" :completed "max_tokens" :failed "max_turn_requests" :failed
          "refusal" :rejected "cancelled" :canceled}
         life/stop-reason->work-state))
  (is (= {:completed "end_turn" :input-required "end_turn" :auth-required "end_turn"
          :failed "max_turn_requests" :rejected "refusal" :canceled "cancelled"}
         life/work-state->stop-reason))
  (is (= {:queued :submitted :running :working :succeeded :completed :failed :failed :cancelled :canceled}
         life/run-state->work-state))
  (is (= {:submitted :queued :working :running :input-required :running :auth-required :running
          :completed :succeeded :failed :failed :canceled :cancelled :rejected :failed}
         life/work-state->run-state)))

(deftest no-terminal-state-leaves-terminal
  (doseq [w life/terminal-states]
    (is (life/terminal? (life/task-state->work-state (life/work-state->task-state w))) (str w))
    (is (life/terminal? (life/run-state->work-state (life/work-state->run-state w))) (str w))
    (is (life/terminal? (life/stop-reason->work-state (life/work-state->stop-reason w))) (str w)))
  (doseq [sr life/acp-stop-reasons]
    (is (life/terminal? (life/stop-reason->work-state sr)) (str sr " ends at a terminal state")))
  (doseq [r [:succeeded :failed :cancelled]]
    (is (life/terminal? (life/run-state->work-state r)))))

(deftest documented-bijections-round-trip
  (doseq [s (rest life/a2a-task-states)]
    (is (= s (life/work-state->task-state (life/task-state->work-state s)))))
  (doseq [w life/work-states]
    (is (= w (life/task-state->work-state (life/work-state->task-state w)))))
  (doseq [r life/run-states]
    (is (= r (life/work-state->run-state (life/run-state->work-state r)))))
  (testing "stop-reason->run-state inverts run-state->stop-reason on terminal runs"
    (doseq [r [:succeeded :failed :cancelled]]
      (is (= r (life/stop-reason->run-state (life/run-state->stop-reason r)))))))

;; Table mutants: every row is load-bearing.
(defn- row-drops [tbl] (mapv (fn [k] [(str "drop-" k) (dissoc tbl k)]) (keys tbl)))

(deftest-mutations task-state-table-rows life/task-state->work-state
  (row-drops life/task-state->work-state)
  (fn [] (is (= (set life/a2a-task-states) (set (keys life/task-state->work-state))))
    (doseq [s (rest life/a2a-task-states)] (is (some? (life/task-state->work-state s))))))

(deftest-mutations stop-reason-table-rows life/stop-reason->work-state
  (row-drops life/stop-reason->work-state)
  (fn [] (doseq [sr life/acp-stop-reasons] (is (life/terminal? (life/stop-reason->work-state sr))))))

(deftest-mutations work-state-run-table-rows life/work-state->run-state
  (row-drops life/work-state->run-state)
  (fn [] (doseq [w life/work-states] (is (m/validate life/RunState (life/work-state->run-state w))))))

;; ---------------------------------------------------------------------------
;; Composed projections: golden over the whole domain + schema trifecta

(def ^:private ts-cases (domain-cases (conj life/a2a-task-states nil "working")))
(def ^:private rs-cases (domain-cases (conj life/run-states nil :bogus)))
(def ^:private sr-cases (domain-cases (conj life/acp-stop-reasons nil "stop")))

(deftrifecta run-state-to-task-state life/run-state->task-state
  {:golden-path "test/golden/lifecycle/run-state-to-task-state.edn" :cases rs-cases
   :mutations [["always-nil" (constantly nil)]
               ["no-cancel" #(when-not (= :cancelled %) (life/run-state->task-state %))]]})
(deftrifecta-from-schema run-state-to-task-state-schema life/run-state->task-state
  {:in life/RunState :out life/TaskState
   :rel (fn [rs ts] (= (life/run-state->work-state rs) (life/task-state->work-state ts)))})

(deftrifecta task-state-to-run-state life/task-state->run-state
  {:golden-path "test/golden/lifecycle/task-state-to-run-state.edn" :cases ts-cases
   :mutations [["always-nil" (constantly nil)]
               ["rejected-is-cancelled" #(if (= "TASK_STATE_REJECTED" %) :cancelled (life/task-state->run-state %))]]})
(deftrifecta-from-schema task-state-to-run-state-schema life/task-state->run-state
  {:in (into [:enum] (rest life/a2a-task-states)) :out life/RunState
   :rel (fn [ts rs] (= (life/terminal? (life/task-state->work-state ts))
                       (life/terminal? (life/run-state->work-state rs))))})

(deftrifecta task-state-to-stop-reason life/task-state->stop-reason
  {:golden-path "test/golden/lifecycle/task-state-to-stop-reason.edn" :cases ts-cases
   :mutations [["always-nil" (constantly nil)]
               ["always-end-turn" (constantly "end_turn")]]})
(deftrifecta-from-schema task-state-to-stop-reason-schema life/task-state->stop-reason
  {:in life/TaskState :out [:maybe life/StopReason]
   :rel (fn [ts sr] (= (nil? sr) (not (contains? (set/union life/terminal-states life/interrupted-states)
                                                   (life/task-state->work-state ts)))))})

(deftrifecta stop-reason-to-task-state life/stop-reason->task-state
  {:golden-path "test/golden/lifecycle/stop-reason-to-task-state.edn" :cases sr-cases
   :mutations [["always-nil" (constantly nil)]
               ["always-completed" (constantly "TASK_STATE_COMPLETED")]]})
(deftrifecta-from-schema stop-reason-to-task-state-schema life/stop-reason->task-state
  {:in life/StopReason :out life/TaskState
   :rel (fn [_ ts] (life/terminal? (life/task-state->work-state ts)))})

(deftrifecta run-state-to-stop-reason life/run-state->stop-reason
  {:golden-path "test/golden/lifecycle/run-state-to-stop-reason.edn" :cases rs-cases
   :mutations [["always-nil" (constantly nil)]
               ["always-end-turn" (constantly "end_turn")]]})
(deftrifecta-from-schema run-state-to-stop-reason-schema life/run-state->stop-reason
  {:in life/RunState :out [:maybe life/StopReason]
   :rel (fn [rs sr] (= (nil? sr) (contains? #{:queued :running} rs)))})

(deftrifecta stop-reason-to-run-state life/stop-reason->run-state
  {:golden-path "test/golden/lifecycle/stop-reason-to-run-state.edn" :cases sr-cases
   :mutations [["always-nil" (constantly nil)]
               ["always-failed" (constantly :failed)]
               ["refusal-cancelled" #(if (= "refusal" %) :cancelled (life/stop-reason->run-state %))]]})
(deftrifecta-from-schema stop-reason-to-run-state-schema life/stop-reason->run-state
  {:in life/StopReason :out life/RunState
   :rel (fn [sr rs] (and (life/terminal? (life/run-state->work-state rs))
                         (= rs (life/work-state->run-state (life/stop-reason->work-state sr)))))})
