(ns bb-agent.atomic-io-move-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.atomic-io :as aio]
            [bb-agent.blood-db :as blood-db]
            [bb-agent.platform :as platform]
            [bb-agent.test-support :as ts]
            [clojure.test :refer [deftest is testing]])
  (:import (java.io IOException)
           (java.nio.charset StandardCharsets)
           (java.nio.file AtomicMoveNotSupportedException Files
                          StandardCopyOption)))

(deftest write-private-file-atomic-write-and-0600-perms
  (let [dir (fs/create-temp-dir {:prefix "theseus-aio-move-"})
        target (fs/path dir "secret.txt")]
    (try
      (aio/write-private-file! target "initial-secret")
      (is (fs/regular-file? target))
      (is (= "initial-secret" (slurp (str target))))
      (when (platform/posix-perms-supported?)
        (is (= "rw-------" (fs/posix->str (fs/posix-file-permissions target)))))
      (testing "subsequent write atomically replaces content and keeps 0600"
        (aio/write-private-file! target "updated-secret")
        (is (= "updated-secret" (slurp (str target))))
        (when (platform/posix-perms-supported?)
          (is (= "rw-------" (fs/posix->str (fs/posix-file-permissions target)))))
        (is (= [(fs/file-name target)]
               (mapv fs/file-name (fs/list-dir dir)))))
      (finally
        (fs/delete-tree dir)))))

(deftest atomic-move-not-supported-falls-back-to-replace
  (let [dir (fs/create-temp-dir {:prefix "theseus-aio-exdev-"})
        tmp (fs/path dir "src.tmp")
        target (fs/path dir "dst.edn")
        calls (atom [])]
    (try
      (spit (str tmp) "{:moved true}")
      (with-redefs [aio/files-move!
                    (fn [t dst opts]
                      (let [opt-set (set opts)]
                        (swap! calls conj opt-set)
                        (if (contains? opt-set StandardCopyOption/ATOMIC_MOVE)
                          (throw (AtomicMoveNotSupportedException.
                                  (str t) (str dst) "cross-device link"))
                          (Files/move t dst opts))))]
        (aio/move-atomic-or-replace! tmp target))
      (is (= 2 (count @calls)))
      (is (contains? (first @calls) StandardCopyOption/ATOMIC_MOVE))
      (is (= #{StandardCopyOption/REPLACE_EXISTING} (second @calls)))
      (is (not (fs/exists? tmp)))
      (is (= "{:moved true}" (slurp (str target))))
      (finally
        (fs/delete-tree dir)))))

(deftest unsupported-operation-falls-back-to-replace
  (let [dir (fs/create-temp-dir {:prefix "theseus-aio-uoe-"})
        tmp (fs/path dir "src.tmp")
        target (fs/path dir "dst.edn")
        calls (atom [])]
    (try
      (spit (str tmp) "{:fallback :uoe}")
      (with-redefs [aio/files-move!
                    (fn [t dst opts]
                      (let [opt-set (set opts)]
                        (swap! calls conj opt-set)
                        (if (contains? opt-set StandardCopyOption/ATOMIC_MOVE)
                          (throw (UnsupportedOperationException. "non-posix fs"))
                          (Files/move t dst opts))))]
        (aio/move-atomic-or-replace! tmp target))
      (is (= 2 (count @calls)))
      (is (= #{StandardCopyOption/REPLACE_EXISTING} (second @calls)))
      (is (= "{:fallback :uoe}" (slurp (str target))))
      (finally
        (fs/delete-tree dir)))))

(deftest real-io-exception-propagates-without-fallback
  (let [dir (fs/create-temp-dir {:prefix "theseus-aio-enospc-"})
        tmp (fs/path dir "src.tmp")
        target (fs/path dir "dst.edn")
        calls (atom 0)]
    (try
      (spit (str tmp) "{:payload 1}")
      (with-redefs [aio/files-move!
                    (fn [_t _dst _opts]
                      (swap! calls inc)
                      (throw (IOException. "No space left on device")))]
        (let [thrown (try
                       (aio/move-atomic-or-replace! tmp target)
                       nil
                       (catch IOException e e))]
          (is (instance? IOException thrown))
          (is (= "No space left on device" (.getMessage ^IOException thrown)))
          (is (= 1 @calls)
              "must not fall back to REPLACE_EXISTING on real I/O errors")))
      (finally
        (fs/delete-tree dir)))))

(deftest blooddb-export-parquet-produces-valid-magic-bytes
  (ts/live (blood-db/available?)
    (let [dir (fs/create-temp-dir {:prefix "theseus-blooddb-parquet-"})
          db (str (fs/path dir "smoke.bdb"))
          bin (blood-db/resolve-bin)]
      (try
        (let [init-res (p/sh bin "init" db "--format" "v2" "--memory")
              put-res (p/sh bin "put" db "mem/smoke" "{\"kind\":\"smoke\",\"n\":1}")
              export-res (p/sh {:out :bytes}
                               bin "export" db "--format" "parquet" "--prefix" "mem/")
              ^bytes parquet-bytes (:out export-res)
              n (alength parquet-bytes)
              head-magic (String. parquet-bytes 0 (min 4 n) StandardCharsets/US_ASCII)
              tail-magic (when (>= n 8)
                           (String. parquet-bytes (- n 4) 4 StandardCharsets/US_ASCII))]
          (is (zero? (:exit init-res)) (str "init failed: " (:err init-res)))
          (is (zero? (:exit put-res)) (str "put failed: " (:err put-res)))
          (is (zero? (:exit export-res)) (str "export failed: " (:err export-res)))
          (is (> n 8) "parquet output must be non-empty")
          (is (= "PAR1" head-magic))
          (is (= "PAR1" tail-magic)))
        (finally
          (fs/delete-tree dir))))))
