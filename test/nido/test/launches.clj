(ns nido.test.launches
  "Fakes of `nido.coordinator.agent/launch!` for tests of what calls it. A fake is written as the
   report its call comes to — what a review reads of it — and `as-answer` gives it to the caller as
   launch! would: the JobAnswer of a Job that succeeded with that report as its typed output, which
   `nido.review.launch/answer-report` reads back unchanged.")

(defn ^{:malli/schema [:=> [:cat :any] fn?]} as-answer
  "`fake`, a fn of a call answering its report, as a fake of launch! answering a JobAnswer."
  [fake]
  (fn [call]
    {:answer :succeeded :job "fake-job" :output (fake call)}))
