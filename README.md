# clj-rocksdb

A self-contained Clojure wrapper around [RocksDB](https://rocksdb.org), providing all necessary binaries via [RocksDB Java API](https://github.com/facebook/rocksdb/tree/master/java/src/main/java/org/rocksdb).

This is a fork of [kotyo/clj-rocksdb](https://github.com/kotyo/clj-rocksdb) with:
- Updated RocksDB to 9.7.3
- Added `multi-get` support for efficient batch key retrieval

The source code and documentation is based on [Factual/clj-leveldb](https://github.com/Factual/clj-leveldb).

## Usage

**deps.edn:**
```clj
org.replikativ/clj-rocksdb {:mvn/version "0.1.33"}
```

**Leiningen:**
```clj
[org.replikativ/clj-rocksdb "0.1.33"]
```

To create or access a database, use `clj-rocksdb/create-db`.
The returned database object can be used with `clj-rocksdb/get`, `multi-get`, `put`, `delete`, `batch`, and `iterator`.

RocksDB stores keys and values as byte arrays, and by default so does this
wrapper: the encoders and decoders are `identity`. (A string passed in is
written as its UTF-8 bytes, but comes back as a byte array.) You can define
your own in `create-db`, for example to use UTF-8 strings:

```clj
clj-rocksdb> (defn utf8 ^bytes [^String s] (.getBytes s java.nio.charset.StandardCharsets/UTF_8))
clj-rocksdb> (defn from-utf8 [^bytes ba] (String. ba java.nio.charset.StandardCharsets/UTF_8))
clj-rocksdb> (def db (create-db "/tmp/rocksdb"
                       {:key-encoder utf8 :key-decoder from-utf8
                        :val-encoder utf8 :val-decoder from-utf8}))
#'clj-rocksdb/db
clj-rocksdb> (put db "a" "b")
nil
clj-rocksdb> (get db "a")
"b"
```

Key order is RocksDB's bytewise order of the encoded keys, which is what
`iterator` ranges follow.

A decoder that deserializes, such as `nippy/thaw`, trusts whatever bytes are
in the store: anyone who can write to the database directory chooses what it
reconstructs, and deserializers have had remote-code-execution bugs. Prefer
raw bytes or a data-only format. If you do use nippy, use 3.10.0 or later and
pass `thaw` a restrictive `:serializable-allowlist`.

Both `put` and `delete` can take multiple values, which will be written in batch:

```clj
clj-rocksdb> (put db "a" "b" "c" "d" "e" "f")
nil
clj-rocksdb> (delete db "a" "c" "e")
nil
```

If you need to batch a collection of puts and deletes, use `batch`:

```clj
clj-rocksdb> (batch db {:put ["a" "b" "c" "d"] :delete ["j" "k" "l"]})
```

To efficiently read multiple keys in a single call, use `multi-get`:

```clj
clj-rocksdb> (put db "a" "b" "c" "d" "e" "f")
nil
clj-rocksdb> (multi-get db ["a" "c" "e" "missing"])
{"a" "b", "c" "d", "e" "f"}
```

Note: `multi-get` returns a sparse map - keys that don't exist are not included in the result. This uses RocksDB's `multiGetAsList` API for efficient batch retrieval.

We can also get a sequence of all key/value pairs, either in the entire database or within a given range using `iterator`:

```clj
clj-rocksdb> (put db "a" "b" "c" "d" "e" "f")
nil
clj-rocksdb> (iterator db)
(["a" "b"] ["c" "d"] ["e" "f"])
clj-rocksdb> (iterator db "c" nil)
(["c" "d"] ["e" "f"])
clj-rocksdb> (iterator db nil "c")
(["a" "b"] ["c" "d"])
```

Syncing writes to disk can be forced via `sync`, and compaction can be forced via `compact`.


## License

Originally by [kotyo](https://github.com/kotyo/clj-rocksdb).

EPL-v1.0 - Distributed under the Eclipse Public License, the same as Clojure.

## Compare-and-set

Open the database with `:transactional? true` and you get an atomic
compare-and-set, built on RocksDB's `OptimisticTransactionDB`:

```clojure
(def db (r/create-db "/tmp/db" {:transactional? true
                                :key-encoder utf8 :key-decoder from-utf8
                                :val-encoder utf8 :val-decoder from-utf8}))

(r/compare-and-set! db "k" r/absent "first")   ;; => true,  only if the key is absent
(r/compare-and-set! db "k" "first" "second")   ;; => true,  only if it still holds "first"
(r/compare-and-set! db "k" "first" "third")    ;; => false, it holds "second" now
```

The comparison is on bytes: `expected` is encoded with the value encoder and
compared with the stored bytes, so the encoder has to give equal values equal
bytes.

Both halves of the compare-and-set are enforced. The stored value is compared against
what you expected, and the read is taken with `getForUpdate` so it becomes a precondition
of the commit — a write by anyone else between your read and your commit refuses the
transaction. A refusal is `false`, not an exception; it is the answer, not a failure.

The option costs nothing when unused: an `OptimisticTransactionDB` *is* a `RocksDB`, so
every other operation behaves identically.
