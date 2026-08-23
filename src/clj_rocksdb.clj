(ns clj-rocksdb
  (:refer-clojure :exclude [get sync])
  (:require
    [byte-streams :as bs])
  (:import
    [java.io
     Closeable]))

(import
  '[org.rocksdb
    WriteBatch
    RocksIterator
    Options
    ReadOptions
    WriteOptions
    CompressionType
    RocksDB
    RocksDBException
    OptimisticTransactionDB
    Transaction
    Status$Code])

;;;

(defn- closeable-seq
  "Creates a seq which can be closed, given a latch which can be closed
   and dereferenced to check whether it's already been closed."
  [s close-fn]
  (reify
    Closeable
    (close [this] (close-fn))

    clojure.lang.Sequential
    clojure.lang.ISeq
    clojure.lang.Seqable
    clojure.lang.IPersistentCollection
    (equiv [this x]
      (loop [a this, b x]
        (if (or (empty? a) (empty? b))
          (and (empty? a) (empty? b))
          (if (= (first x) (first b))
            (recur (rest a) (rest b))
            false))))
    (empty [_]
      [])
    (count [_]
      (count s))
    (cons [_ a]
      (cons a s))
    (next [_]
      (next s))
    (more [this]
      (let [rst (next this)]
        (if (empty? rst)
          '()
          rst)))
    (first [_]
      (first s))
    (seq [_]
      (seq s))))

(deftype close-type [iterator]
  Object
  (finalize [_] (.close iterator))
  clojure.lang.IFn
  (invoke [_] (.close iterator)))

(defn- iterator-seq- [^RocksIterator iterator start end reverse? key-decoder key-encoder val-decoder]
  (if start
    (if reverse?
      (.seekForPrev ^RocksIterator iterator (bs/to-byte-array (key-encoder start)))
      (.seek ^RocksIterator iterator (bs/to-byte-array (key-encoder start))))
    (if reverse?
      (.seekToLast ^RocksIterator iterator)
      (.seekToFirst ^RocksIterator iterator)))

  (let [iter-step-fn (if reverse? #(doto % .prev) #(doto % .next))
        iter (fn iter [it]
               (if-not (.isValid it) '()
                       (lazy-seq (cons [(.key it) (.value it)]
                                       (iter (iter-step-fn it))))))
        s (iter iterator)
        end-test-fn (if reverse? neg? pos?)
        s (if end
            (let [end (bs/to-byte-array (key-encoder end))]
              (take-while
               #(not (end-test-fn (bs/compare-bytes (first %) end)))
               s))
            s)]
    (closeable-seq
     (map #(vector
            (key-decoder (first %))
            (val-decoder (second %)))
          s)
     (->close-type iterator))))

;;;

(defprotocol IRocksDB
  (^:private ^RocksDB db-  [_])
  (^:private batch- [_] [_ options])
  (^:private iterator- [_] [_ start end reverse?])
  (^:private get- [_ k])
  (^:private multi-get- [_ ks])
  (^:private put- [_ k v options])
  (^:private del- [_ k options])
  (^:private cas- [_ k expected kvs])
  (^:private snapshot- [_]))

(defrecord Snapshot
  [db
   key-decoder
   key-encoder
   val-decoder
   ^ReadOptions read-options]
  IRocksDB
  (snapshot- [this] this)
  (db- [_] (db- db))
  (get- [_ k]
    (val-decoder (.get (db- db) read-options (bs/to-byte-array (key-encoder k)))))
  (multi-get- [_ ks]
    (let [byte-keys (java.util.ArrayList. ^java.util.Collection (mapv #(bs/to-byte-array (key-encoder %)) ks))
          results (.multiGetAsList (db- db) read-options byte-keys)]
      (into {}
            (keep (fn [[k v]] (when v [k (val-decoder v)])))
            (map vector ks results))))
  (iterator- [_ start end reverse?]
    (iterator-seq-
      (.newIterator (db- db) read-options)
      start
      end
      reverse?
      key-decoder
      key-encoder
      val-decoder))
  Closeable
  (close [_]
    (-> read-options .snapshot .close))
  (finalize [this] (.close this)))

(defrecord Batch
  [^RocksDB db
   ^WriteBatch batch
   key-encoder
   val-encoder
   ^WriteOptions options]
  IRocksDB
  (db- [_] db)
  (batch- [this _] this)
  (put- [_ k v _]
    (.put batch
      (bs/to-byte-array (key-encoder k))
      (bs/to-byte-array (val-encoder v))))
  (del- [_ k _]
    (.delete batch (bs/to-byte-array (key-encoder k))))
  Closeable
  (close [_]
    (.write db (or options (WriteOptions.)) batch)
    (.close batch)))

(defrecord DB
  [^RocksDB db
   ;; RETAINED, and not merely tidiness. `RocksDB/open` does NOT take ownership of
   ;; the `Options` handed to it — the native database keeps a pointer to it, so if
   ;; the Java object is collected while the database is open, the next call into
   ;; RocksDB reaches freed memory. It shows up as `pure virtual method called` and
   ;; an abort, with no Java stack trace to work from, which is how it announced
   ;; itself here. Holding it in the record keeps it alive exactly as long as the
   ;; database, and it is closed after.
   ^Options options
   key-decoder
   key-encoder
   val-decoder
   val-encoder]
  Closeable
  (close [_]
    (.close db)
    (when options (.close ^Options options)))
  IRocksDB
  (db- [_]
    db)
  (get- [_ k]
    (let [k (bs/to-byte-array (key-encoder k))]
      (some-> (.get db k)
              val-decoder)))
  (cas- [_ k expected kvs]
    (when-not (instance? OptimisticTransactionDB db)
      (throw (ex-info (str "This database was not opened for transactions, so it cannot "
                           "compare-and-set. Pass `:transactional? true` to `create-db`.")
                      {:type :clj-rocksdb/not-transactional})))
    (let [^OptimisticTransactionDB otdb db
          kb (bs/to-byte-array (key-encoder k))
          expected-bytes (when-not (= ::absent expected)
                           (bs/to-byte-array (val-encoder expected)))]
      (with-open [wo (WriteOptions.)
                  ro (ReadOptions.)]
        (let [^Transaction txn (.beginTransaction otdb wo)]
          (try
            ;; `getForUpdate` rather than `get`: it makes the value read a
            ;; PRECONDITION OF THE COMMIT, so an optimistic transaction fails at
            ;; commit if anyone wrote this key in between. Without it the compare
            ;; below would be a plain read-then-write with a window in the middle.
            (let [current (.getForUpdate txn ro kb true)]
              (if (if expected-bytes
                    (java.util.Arrays/equals ^bytes current ^bytes expected-bytes)
                    (nil? current))
                (do
                  ;; EVERY pair in one transaction. A caller whose logical value
                  ;; spans several keys — konserve stores a blob as its metadata
                  ;; under one key and its value under another — needs them to land
                  ;; together or not at all, and needs the fence to cover the whole
                  ;; set rather than just the key it compared.
                  (doseq [[wk wv] kvs]
                    (.put txn
                          (bs/to-byte-array (key-encoder wk))
                          (bs/to-byte-array (val-encoder wv))))
                  ;; Throws when another writer touched the compared key since the
                  ;; read above; that is the other half of the compare-and-set.
                  (.commit txn)
                  true)
                (do (.rollback txn) false)))
            (catch RocksDBException e
              (.rollback txn)
              (let [code (some-> (.getStatus e) .getCode)]
                (if (contains? #{Status$Code/Busy Status$Code/TryAgain} code)
                  ;; A commit conflict IS the refusal, not an error to propagate.
                  false
                  (throw e))))
            (finally (.close txn)))))))
  (multi-get- [_ ks]
    (let [byte-keys (java.util.ArrayList. ^java.util.Collection (mapv #(bs/to-byte-array (key-encoder %)) ks))
          results (.multiGetAsList db byte-keys)]
      (into {}
            (keep (fn [[k v]] (when v [k (val-decoder v)])))
            (map vector ks results))))
  (put- [_ k v options]
    (let [k (bs/to-byte-array (key-encoder k))
          v (bs/to-byte-array (val-encoder v))]
      (if options
        (.put db k v options)
        (.put db k v))))
  (del- [_ k options]
    (let [k (bs/to-byte-array (key-encoder k))]
      (if options
        (.delete db k options)
        (.delete db k))))
  (snapshot- [this]
    (->Snapshot
      this
      key-decoder
      key-encoder
      val-decoder
      (doto (ReadOptions.)
        (.setSnapshot (.getSnapshot db)))))
  (batch- [this options]
    (->Batch
      db
      (WriteBatch.)
      key-encoder
      val-encoder
      options))
  (iterator- [_ start end reverse?]
    (iterator-seq-
      (.newIterator db)
      start
      end
      reverse?
      key-decoder
      key-encoder
      val-decoder)))

(def ^:private option-setters
  {:create-if-missing? #(.setCreateIfMissing ^Options %1 %2)
   :error-if-exists?   #(.setErrorIfExists ^Options %1 %2)
   :write-buffer-size  #(.setDbWriteBufferSize ^Options %1 %2)
   :block-size         #(.setArenablockSize ^Options %1 %2)
   :max-open-files     #(.setMaxOpenFiles ^Options %1 %2)
   :cache-size         #(.setBlockCacheSize ^Options %1 %2)
   :comparator         #(.setComparator ^Options %1 %2)
   :paranoid-checks?   #(.setParanoidChecks ^Options %1 %2)
   :compress?          #(.setCompressionType ^Options %1 (if % CompressionType/SNAPPY_COMPRESSION CompressionType/NO_COMPRESSION))
   :logger             #(.setLogger ^Options %1 %2)})

(defn create-db
  "Creates a closeable database object, which takes a directory and zero or more options.

   The key and val encoder/decoders are functions for transforming to and from byte-arrays.

   `:transactional? true` opens an OptimisticTransactionDB, which is required for
   [[compare-and-set!]] and costs nothing otherwise — every other operation behaves
   identically, since an OptimisticTransactionDB is a RocksDB."
  [directory
   {:keys [key-decoder
           key-encoder
           val-decoder
           val-encoder
           create-if-missing?
           error-if-exists?
           write-buffer-size
           block-size
           max-open-files
           cache-size
           comparator
           compress?
           paranoid-checks?
           block-restart-interval
           logger]
    :or {key-decoder identity
         key-encoder identity
         val-decoder identity
         val-encoder identity
         compress? true
         cache-size 32
         block-size (* 16 1024)
         write-buffer-size (* 32 1024 1024)
         create-if-missing? true
         error-if-exists? false}
    :as options}]
  (let [db-options (doto (Options.) (.setCreateIfMissing (boolean create-if-missing?)))]
   (->DB
    ;; BEHAVIOUR-PRESERVING, deliberately. The options in this signature have never
    ;; reached RocksDB: `directory` sat INSIDE the `let` whose value was handed to
    ;; `open`, so the ONE-argument overload was selected and the `Options` built
    ;; just above it were discarded. That overload forces create-if-missing, which
    ;; is the only reason anything opened at all.
    ;;
    ;; Applying them now would change behaviour for every existing user — different
    ;; compression, buffer sizes and cache — and `option-setters` has not been
    ;; exercised since it was written, so it does not survive contact: at least
    ;; `:block-size` calls `.setArenablockSize`, which does not exist on `Options`.
    ;; That is worth fixing on its own, not as a side effect of adding transactions.
    (if (:transactional? options)
      ;; An OptimisticTransactionDB IS a RocksDB, so every operation below works
      ;; unchanged; it only ADDS `beginTransaction`. Optimistic rather than
      ;; pessimistic because konserve's fenced writes are expected to succeed:
      ;; conflicts are the exception, so paying for locks on every write would be
      ;; the wrong trade. Conflicts surface at commit instead.
      (OptimisticTransactionDB/open db-options ^String directory)
      (RocksDB/open db-options ^String directory))
    db-options
    key-decoder
    key-encoder
    val-decoder
    val-encoder)))

(defn compare-and-put!
  "Write every pair in `kvs` atomically, but only if `key` currently holds `expected`
   — or, when `expected` is `:clj-rocksdb/absent`, only if `key` is not present.
   Returns true when the write happened, false when it was refused.

   The fence is on ONE key; the write may span several. That is what a caller needs
   whose logical value is stored across more than one key — konserve keeps a blob's
   metadata under one key and its value under another, and both must land together
   or not at all, under the same fence.

   See [[compare-and-set!]] for the single-key case and for what is enforced."
  [db key expected kvs]
  (cas- db key expected kvs))

(defn compare-and-set!
  "Set `key` to `new-value` only if it currently holds `expected` — or, when `expected`
   is `:clj-rocksdb/absent`, only if the key is not present. Returns true when the
   write happened, false when it was refused.

   Requires a database opened with `:transactional? true`.

   Both halves of a compare-and-set are here, and both are needed. The value read is
   compared against `expected`, which establishes that the stored value is the one the
   caller derived their write from; and the read is taken with `getForUpdate`, which
   makes it a precondition of the commit, so the transaction is refused if anyone wrote
   the key in between. The comparison alone would leave a window between the read and
   the write; the precondition alone would not notice that the value was never the one
   expected.

   A commit conflict is reported as `false`, not raised: it is the refusal, not a
   failure of the operation."
  [db key expected new-value]
  (cas- db key expected {key new-value}))

(def absent
  "The `expected` value for [[compare-and-set!]] meaning THE KEY MUST NOT EXIST."
  ::absent)

(defn destroy-db
  "Destroys the database at the specified `directory`."
  [directory]
  (RocksDB/destroyDB
    directory
    (Options.)))

;;;

(defn get
  "Returns the value of `key` for the given database or snapshot. If the key doesn't exist, returns
   `default-value` or nil."
  ([db key]
   (get db key nil))
  ([db key default-value]
   (let [v (get- db key)]
     (if (nil? v)
       default-value
       v))))

(defn multi-get
  "Returns a map of key->value for the given keys. Keys that don't exist are not included
   in the result (sparse map). Uses RocksDB's multiGetAsList for efficient batch retrieval."
  [db keys]
  (if (empty? keys)
    {}
    (multi-get- db keys)))

(defn snapshot
  "Returns a snapshot of the database that can be used with `get` and `iterator`. This implements
   java.io.Closeable, and can leak space in the database if not closed."
  [db]
  (snapshot- db))

(defn iterator
  "Returns a closeable sequence of map entries (accessed with `key` and `val`) that is the inclusive
   range from `start `to `end`.  If exhausted, the sequence is automatically closed."
  ([db]
   (iterator db nil nil))
  ([db start]
   (iterator db start nil))
  ([db start end]
   (iterator- db start end false)))

(defn reverse-iterator
  "Returns a closeable sequence of map entries (accessed with `key` and `val`) that is the inclusive
   range from `start `to `end` in reverse order.  If exhausted, the sequence is automatically closed."
  ([db]
   (reverse-iterator db nil nil))
  ([db start]
   (reverse-iterator db start nil))
  ([db start end]
   (iterator- db start end true)))

(defn put
  "Puts one or more key/value pairs into the given `db`."
  ([db])
     
  ([db key val]
   (put- db key val nil))
  ([db key val & key-vals]
   (with-open [^Batch batch (batch- db nil)]
     (put- batch key val nil)
     (doseq [[k v] (partition 2 key-vals)]
       (put- batch k v nil)))))

(defn delete
  "Deletes one or more keys in the given `db`."
  ([db])
     
  ([db key]
   (del- db key nil))
  ([db key & keys]
   (with-open [^Batch batch (batch- db nil)]
     (del- batch key nil)
     (doseq [k keys]
       (del- batch k nil)))))

(defn sync
  "Forces the database to fsync."
  [db]
  (with-open [^Batch batch (batch- db (doto (WriteOptions.) (.setSync true)))]))
    

(defn stats
  "Returns statistics for the database."
  [db]
  (.getProperty (db- db) "rocksdb.stats"))

(defn bounds
  "Returns a tuple of the lower and upper keys in the database or snapshot."
  [db]
  (let [key-decoder (:key-decoder db)]
    (with-open [^RocksIterator iterator (condp instance? db
                                          DB (.newIterator (db- db))
                                          Snapshot (.newIterator (db- db) (:read-options db)))]
      (doto iterator .seekToFirst)
      (when (.isValid iterator)
        [(-> (doto iterator .seekToFirst) .key key-decoder)
         (-> (doto iterator .seekToLast) .key key-decoder)]))))

(defn compact
  "Forces compaction of database over the given range. If `start` or `end` are nil, they default to
   the full range of the database."
  ([db]
   (compact db nil nil))
  ([db start]
   (compact db start nil))
  ([db start end]
   (let [encoder (:key-encoder db)
         [start' end'] (bounds db)
         start (or start start')
         end (or end end')]
     (when (and start end)
       (.compactRange (db- db)
         (bs/to-byte-array (encoder start))
         (bs/to-byte-array (encoder end)))))))

(defn batch
  "Batch a collection of put and/or delete operations into the supplied `db`.
   Takes a map of the form `{:put [key1 value1 key2 value2] :delete [key3 key4]}`.
   If `:put` key is provided, it must contain an even-length sequence of alternating keys and values."
  ([db])
  ([db {puts :put deletes :delete}]
   (assert (even? (count puts)) ":put option requires even number of keys and values.")
   (with-open [^Batch batch (batch- db nil)]
     (doseq [[k v] (partition 2 puts)]
       (put- batch k v nil))
     (doseq [k deletes]
       (del- batch k nil)))))
