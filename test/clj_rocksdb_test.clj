(ns clj-rocksdb-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [clj-rocksdb :as r]
            [taoensso.nippy :as nippy]
            [clojure.java.io])
  (:import [java.util
            UUID]))

(defn- delete-files-recursively [fname & [silently]]
  (letfn [(delete-f [file]
            (when (.isDirectory file)
              (doseq [child-file (.listFiles file)]
                (delete-f child-file)))
            (clojure.java.io/delete-file file silently))]
    (delete-f (clojure.java.io/file fname))))

(def ^:dynamic db nil)

(defn db-fixture [f]
  (let [db-dir (str "/tmp/clj-rocks-testdb-" (UUID/randomUUID) "/")]
    (with-redefs [db (r/create-db
                      db-dir
                      {:key-encoder nippy/freeze
                       :key-decoder nippy/thaw
                       :val-decoder nippy/thaw
                       :val-encoder nippy/freeze})]
      (f)
      (.close db)
      (delete-files-recursively db-dir))))

(use-fixtures :each db-fixture)

(deftest test-basic-operations
  (r/put db :a :b) 
  (is (= :b
         (r/get db :a)
         (r/get db :a ::foo)))
  (is (= [[:a :b]]
         (r/iterator db)
         (r/iterator db :a)
         (r/iterator db :a :a)
         (r/iterator db :a :c)))
  (is (= []
         (r/iterator db :b)
         (r/iterator db :b :d)))
  (r/delete db :a)
  (is (= nil (r/get db :a)))
  (is (= ::foo (r/get db :a ::foo)))

  (r/put db :a :b :z :y)
  (is (= :b (r/get db :a)))
  (is (= :y (r/get db :z)))

  (is (= [[:a :b] [:z :y]]
         (r/iterator db)))
  (is (= [[:a :b]]
         (r/iterator db :a :x)
         (r/iterator db nil :x)))
  (is (= [[:z :y]]
         (r/iterator db :b)
         (r/iterator db :b :z)))

  (is (= [:a :z] (r/bounds db)))

  (r/compact db)

  (with-open [snapshot (r/snapshot db)]
    (r/delete db :a :z)
    (is (= nil (r/get db :a)))
    (is (= :b (r/get snapshot :a))))

  (r/compact db)

  (r/delete db :a :b :z :y)

  (r/put db :j :k :l :m)
  (is (= :k (r/get db :j)))
  (is (= :m (r/get db :l)))

  (r/batch db)
  (is (= :k (r/get db :j)))
  (is (= :m (r/get db :l)))
  (r/batch db {:put [:r :s :t :u]})
  (is (= :s (r/get db :r)))
  (is (= :u (r/get db :t)))
  (r/batch db {:delete [:r :t]})
  (is (= nil (r/get db :r)))
  (is (= nil (r/get db :t)))

  (r/batch db {:put [:a :b :c :d]
               :delete [:j :l]})
  (is (= :b (r/get db :a)))
  (is (= :d (r/get db :c)))
  (is (= nil (r/get db :j)))
  (is (= nil (r/get db :l)))
  (is (thrown? AssertionError (r/batch db {:put [:a]}))))

(deftest iteartor-with-open-empty-list
  (r/put db :a :b :c :d :e :f) 
  (with-open [it (r/iterator db :x :y)]
   (is (= [] it))))

(deftest reverse-iterator
  (r/put db :a :b :c :d :e :f)
  (is (= [[:e :f] [:c :d] [:a :b]]
         (r/reverse-iterator db)))
  (is (= [[:c :d] [:a :b]]
         (r/reverse-iterator db :c)))
  (is (= [[:e :f] [:c :d]]
          (r/reverse-iterator db nil :c)))
  (is (= [[:c :d]]
          (r/reverse-iterator db :d :b)))
  (is (= []
          (r/reverse-iterator db :0))))

(deftest iterator-stresstest
  (dotimes [i 10000]
    (r/put db {:key i} {:val i}))
  (with-open [it (r/iterator db)]
    (is (= 10000 (count it)))))

;;; Compare-and-set. Its own database per test, since it needs
;;; `:transactional? true` and the shared fixture opens a plain RocksDB.

(defn- with-transactional-db
  "Open a transactional database, run `f` with it, and clean up."
  [f]
  (let [dir (str "/tmp/clj-rocks-cas-" (UUID/randomUUID) "/")
        db (r/create-db dir {:transactional? true
                             :create-if-missing? true
                             :key-encoder nippy/freeze
                             :key-decoder nippy/thaw
                             :val-encoder nippy/freeze
                             :val-decoder nippy/thaw})]
    (try (f db)
         (finally (.close db) (delete-files-recursively dir)))))

(deftest test-compare-and-set
  (with-transactional-db
    (fn [db]
      (is (true? (r/compare-and-set! db :k r/absent :one))
          "create-if-absent succeeds on a missing key")
      (is (= :one (r/get db :k)))
      (is (false? (r/compare-and-set! db :k r/absent :two))
          "and is refused once the key exists")
      (is (= :one (r/get db :k)) "the refused write must not have landed")
      (is (true? (r/compare-and-set! db :k :one :three))
          "a write on the value we read succeeds")
      (is (false? (r/compare-and-set! db :k :one :four))
          "the same expectation a second time is refused")
      (is (= :three (r/get db :k)) "the loser must not have overwritten the winner"))))

(deftest test-compare-and-set-requires-a-transactional-db
  (is (thrown? clojure.lang.ExceptionInfo (r/compare-and-set! db :k r/absent :v))
      "a plain database refuses rather than writing unconditionally"))

(deftest test-compare-and-set-under-contention
  ;; The point of `getForUpdate`. Threads read, then write against what they read;
  ;; without the commit precondition two of them can read the same value and both
  ;; succeed, losing an increment. Asserted on the count AND on conflicts actually
  ;; having happened, so a run that never raced cannot pass for the wrong reason.
  (with-transactional-db
    (fn [db]
      (let [threads 4
            per-thread 50
            conflicts (atom 0)]
        (r/put db :counter 0)
        (let [fs (doall
                  (for [_ (range threads)]
                    (future
                      (dotimes [_ per-thread]
                        (loop []
                          (let [current (r/get db :counter)]
                            (when-not (r/compare-and-set! db :counter current (inc current))
                              (swap! conflicts inc)
                              (recur))))))))]
          (doseq [f fs] @f))
        (is (= (* threads per-thread) (r/get db :counter))
            "no increment may be lost")
        (is (pos? @conflicts)
            (str "the threads must actually have contended (" @conflicts
                 " conflicts); a run with none proves nothing"))))))

(deftest test-compare-and-put-writes-every-key-or-none
  ;; The fence is on one key; the write spans several. Both must land under it,
  ;; which is what a value stored across more than one key needs.
  (with-transactional-db
    (fn [db]
      (r/put db :meta {:rev 1})
      (is (true? (r/compare-and-put! db :meta {:rev 1} {:meta {:rev 2} :value :v2})))
      (is (= {:rev 2} (r/get db :meta)))
      (is (= :v2 (r/get db :value)) "the second key landed under the same fence")
      (is (false? (r/compare-and-put! db :meta {:rev 1} {:meta {:rev 3} :value :v3}))
          "a stale expectation is refused")
      (is (= {:rev 2} (r/get db :meta)) "and neither key moved")
      (is (= :v2 (r/get db :value))))))
