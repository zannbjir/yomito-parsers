# Selective Port `upstream/master` → Yomito Parsers — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Memindahkan parser baru (manga & novel) dan perbaikan parser lama dari `upstream/master` ke Yomito tanpa merusak model, parser kustom, dan hook Cloudflare milik Yomito, sampai build 100% hijau.

**Architecture:** Repo ini masih memakai struktur lama (model in-tree + `MangaLoaderContext` kustom + KSP-generated `MangaParserSource`). Upstream sudah memisahkan contract/model dan menambah status `BOOK`, helper teks, serta parser baru. Porting dilakukan selektif: file baru disalin utuh, file milik Yomito dipertahankan, konflik registrasi KSP diselesaikan dengan memilih satu implementasi per source, lalu API pendukung minimal ditambahkan.

**Tech Stack:** Kotlin/JVM 17, Gradle 9, KSP (`kotatsu-parsers-ksp`), Jsoup, OkHttp, kotlinx.coroutines, JUnit 5.

**Spec:** Instruksi pengguna dalam sesi ini (6 aturan porting selektif).

## Global Constraints

- JANGAN menyentuh/menimpa `src/main/kotlin/org/koitharu/kotatsu/parsers/model/` selain menambah nilai enum yang benar-benar dibutuhkan (`ContentType.BOOK`).
- JANGAN mengambil `ParsersBundleImpl.kt` dari upstream (di repo ini file itu tidak ada; bundle dibuat oleh KSP).
- Pertahankan source kustom Yomito: `site/id/CGBUM.kt`, `site/id/Ikiru.kt`, `site/mangareader/id/KumoPoi.kt`, `site/madara/id/MgKomik.kt`, `site/id/Ryzukomik.kt`, `site/id/Yuribase.kt`, `site/id/CosmicScan.kt`, serta hook `requestCloudflareVerification`.
- Satu `@MangaSourceParser(name=...)` hanya boleh punya satu kelas aktif; KSP akan menghasilkan enum duplikat jika tidak.
- Abaikan folder `.claude/`.
- Verifikasi akhir: `.\gradlew.bat build` (proyek JVM; `testDebugUnitTest`/`compileDebugKotlin` tidak ada di proyek ini) harus sukses.

## Review Focus

- Duplikasi nama source setelah file baru ditambahkan (KSP duplicate enum) — dicek dengan pemindaian anotasi.
- Source yang sudah dikustomisasi Yomito tertimpa versi upstream — dicek dengan `git diff <merge-base> HEAD -- <file>`.
- Parser novel membutuhkan `ContentType.BOOK`, `htmlPageUrl`, `textPages`, `plainTextToHtml`, `toChapterHtml` — harus tersedia.
- Parser baru memakai API `MangaParserSource` yang dihasilkan KSP; file baru harus benar-benar teranotasi dan tidak memanggil enum yang tidak ada.
- Case-only filename conflict di Windows (`RyzuKomik` vs `Ryzukomik`, `YuriBase` vs `Yuribase`) tidak boleh menyisakan dua entri index.

---

### Task 1: Amankan Source Yomito & Hilangkan Duplikasi Registrasi

**Files:**
- Delete (upstream duplicate, Yomito-owned dipertahankan):
  - `src/main/kotlin/org/koitharu/kotatsu/parsers/site/id/Mgkomik.kt`
  - `src/main/kotlin/org/koitharu/kotatsu/parsers/site/en/ArvenScans.kt`
  - `src/main/kotlin/org/koitharu/kotatsu/parsers/site/fr/Aniverse.kt`
  - `src/main/kotlin/org/koitharu/kotatsu/parsers/site/mangak/en/MangaK.kt`
  - `src/main/kotlin/org/koitharu/kotatsu/parsers/site/id/Manhwaku.kt`
- Restore versi Yomito (hapus entri index upstream, checkout HEAD):
  - `src/main/kotlin/org/koitharu/kotatsu/parsers/site/id/Ryzukomik.kt` (pertahankan nama lama)
  - `src/main/kotlin/org/koitharu/kotatsu/parsers/site/id/Yuribase.kt` (pertahankan nama lama)
- Delete file lama yang sudah dipindahkan upstream (bukan kustomisasi Yomito):
  - `site/iken/en/PhiliaScans.kt`
  - `site/madara/ar/ArabToons.kt`
  - `site/madara/en/MadaraDex.kt`
  - `site/madara/en/TopManhua.kt`
  - `site/madara/en/TheBlank.kt`
  - `site/madara/es/MhScans.kt`
  - `site/madara/id/Roseveil.kt`
  - `site/mangareader/en/Elftoon.kt`
  - `site/mangareader/es/CerberuSeries.kt`

**Interfaces:**
- Produces: tepat satu kelas `@MangaSourceParser` per nama source; tidak ada pasangan file case-only.

- [ ] **Step 1: Verifikasi file staged identik upstream**

Run: bandingkan `git hash-object <file>` dengan `git rev-parse upstream/master:<file>` untuk 67 file staged.
Expected: 0 perbedaan (sudah terverifikasi saat perencanaan).

- [ ] **Step 2: Hapus file duplikat upstream untuk source milik Yomito**

```powershell
git rm -f src/main/kotlin/org/koitharu/kotatsu/parsers/site/id/Mgkomik.kt `
  src/main/kotlin/org/koitharu/kotatsu/parsers/site/en/ArvenScans.kt `
  src/main/kotlin/org/koitharu/kotatsu/parsers/site/fr/Aniverse.kt `
  src/main/kotlin/org/koitharu/kotatsu/parsers/site/mangak/en/MangaK.kt `
  src/main/kotlin/org/koitharu/kotatsu/parsers/site/id/Manhwaku.kt
```

- [ ] **Step 3: Kembalikan dua parser Yomito yang bentrok case**

```powershell
git rm --cached src/main/kotlin/org/koitharu/kotatsu/parsers/site/id/RyzuKomik.kt
git rm --cached src/main/kotlin/org/koitharu/kotatsu/parsers/site/id/YuriBase.kt
git checkout HEAD -- src/main/kotlin/org/koitharu/kotatsu/parsers/site/id/Ryzukomik.kt
git checkout HEAD -- src/main/kotlin/org/koitharu/kotatsu/parsers/site/id/Yuribase.kt
```

Expected: `git ls-files site/id | Select-String 'Ryz|Yuri'` hanya menampilkan nama lama; isi file = versi HEAD Yomito.

- [ ] **Step 4: Hapus file lama yang digantikan versi baru upstream**

```powershell
git rm -f <9 path pada daftar di atas>
```

- [ ] **Step 5: Scan duplikasi anotasi**

Run: script PowerShell yang mengekstrak `@MangaSourceParser("NAME"` dari semua file `site/**/*.kt` dan mencetak nama yang muncul >1.
Expected: output kosong.

- [ ] **Step 6: Commit**

```bash
git add -A src/main/kotlin/org/koitharu/kotatsu/parsers/site
git commit -m "chore(parsers): resolve duplicate registrations after upstream import"
```

---

### Task 2: Tambahkan Enum `BOOK` dan Helper `TextChapters`

**Files:**
- Modify: `src/main/kotlin/org/koitharu/kotatsu/parsers/model/ContentType.kt`
- Create: `src/main/kotlin/org/koitharu/kotatsu/parsers/util/TextChapters.kt`

**Interfaces:**
- Produces: `ContentType.BOOK` (nilai terakhir enum), `MangaLoaderContext.htmlPageUrl(html: String): String`, `textPages(chapter: MangaChapter, source: MangaSource): List<MangaPage>`, `plainTextToHtml(text: String): String`, `Element.toChapterHtml(baseUrl: String): String`.
- Consumes: `LONG_HASH_SEED` (internal, `util/String.kt`), `MangaLoaderContext.encodeBase64`, `MangaPage`, `MangaChapter`, `MangaSource`.

- [ ] **Step 1: Tambahkan `BOOK` di akhir `ContentType`**

Tambahkan setelah `OTHER`:

```kotlin
	/**
	 * A text source: books. Chapters are text, not images, and are delivered exactly as for [NOVEL].
	 */
	BOOK,
```

- [ ] **Step 2: Salin `TextChapters.kt` dari upstream**

`git show upstream/master:src/main/kotlin/org/koitharu/kotatsu/parsers/util/TextChapters.kt > src/main/kotlin/org/koitharu/kotatsu/parsers/util/TextChapters.kt`
Expected: file berisi `htmlPageUrl`, `textPages`, `plainTextToHtml`, `toChapterHtml`.

- [ ] **Step 3: Compile sementara**

Run: `.\gradlew.bat compileKotlin --console=plain`
Expected: error yang tersisa hanya berasal dari file parser baru (bukan `BOOK`/`TextChapters`).

- [ ] **Step 4: Commit**

```bash
git add src/main/kotlin/org/koitharu/kotatsu/parsers/model/ContentType.kt src/main/kotlin/org/koitharu/kotatsu/parsers/util/TextChapters.kt
git commit -m "feat(model): add BOOK content type and text chapter helpers"
```

---

### Task 3: Perbaiki API/Parser Baru Sampai `compileKotlin` Hijau

**Files:**
- Modify: file parser baru mana pun yang gagal kompilasi (daftar final dari output Gradle).
- Possibly modify (hanya jika dibutuhkan kompilasi): `util/*.kt`, `network/UserAgents.kt`, `core/PagedMangaParser.kt`, `MangaLoaderContext.kt`.

**Interfaces:**
- Consumes: `MangaParserSource` generated oleh KSP; semua nilai enum harus berasal dari anotasi parser yang ada.
- Produces: `compileKotlin` sukses.

- [ ] **Step 1: Jalankan kompilasi dan simpan daftar error**

Run: `.\gradlew.bat compileKotlin --console=plain 2>&1 | Tee-Object -FilePath build/compile-errors.log`
Expected: daftar error `e: file:line`.

- [ ] **Step 2: Perbaiki error secara berkelompok**

Aturan:
1. Import/package salah → sesuaikan ke `org.koitharu.kotatsu.parsers.*` Yomito.
2. Simbol util hilang → cek apakah ada di upstream (`git show upstream/master:<path>`); jika ya, salin fungsi terkait, jangan menimpa file Yomito.
3. Method/interface beda → pertahankan signature Yomito; ubah parser baru.
4. `MangaParserSource.X` tidak ada → pastikan parser beranotasi `@MangaSourceParser("X", ...)`; jangan menambah enum manual.
5. Jangan mengubah perilaku `requestCloudflareVerification`, `Ikiru`, `KumoPoi`, `CGBUM`, `MgKomik`, atau model lain.

- [ ] **Step 3: Ulangi sampai hijau**

Run: `.\gradlew.bat compileKotlin --console=plain`
Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 4: Commit**

```bash
git add -A
git commit -m "fix(parsers): adapt upstream parsers to Yomito APIs"
```

---

### Task 4: Sinkronkan Perbaikan Parser Lama yang Tidak Dikustomisasi Yomito

**Files:**
- Modify: hanya file `site/**` yang:
  - berubah di upstream sejak merge-base, DAN
  - tidak berubah di HEAD Yomito sejak merge-base, DAN
  - bukan file baru yang sudah diimpor.

**Interfaces:**
- Consumes: `git merge-base HEAD upstream/master` = `47f8d4dec706beaab9b1392de033b671f1d840a1`.
- Produces: parser lama menerima fix upstream tanpa menyentuh 118 file yang juga diubah Yomito.

- [ ] **Step 1: Hitung daftar file aman**

```powershell
$mb = git merge-base HEAD upstream/master
$up = git diff --name-only --diff-filter=M $mb upstream/master -- src/main/kotlin/org/koitharu/kotatsu/parsers/site
$yo = git diff --name-only $mb HEAD -- src/main/kotlin/org/koitharu/kotatsu/parsers/site
$safe = $up | Where-Object { $_ -notin $yo }
```

- [ ] **Step 2: Salin file aman dari upstream**

```powershell
foreach ($f in $safe) { git show "upstream/master:$f" | Set-Content -NoNewline $f }
```

- [ ] **Step 3: Compile ulang dan perbaiki regresi**

Run: `.\gradlew.bat compileKotlin --console=plain`
Expected: `BUILD SUCCESSFUL`; jika ada parser lama memakai API yang belum ada, salin helper terkait dari upstream.

- [ ] **Step 4: Commit**

```bash
git add -A src/main/kotlin/org/koitharu/kotatsu/parsers/site
git commit -m "chore(parsers): sync upstream fixes for unmodified sources"
```

---

### Task 5: Verifikasi Akhir & Ringkasan

**Files:**
- No source changes expected; perbaiki hanya jika build menemukan masalah.

- [ ] **Step 1: Build penuh**

Run: `.\gradlew.bat build --console=plain`
Expected: `BUILD SUCCESSFUL`, termasuk `test`.

- [ ] **Step 2: Jika test gagal karena jaringan, jalankan compile + unit test offline**

Run: `.\gradlew.bat compileKotlin test --tests "org.koitharu.kotatsu.parsers.util.*" --console=plain`
Expected: PASS untuk unit test non-jaringan.

- [ ] **Step 3: Verifikasi larangan**

Run:
```powershell
git diff --name-only HEAD | Select-String "parsers/model/|ParsersBundleImpl"
```
Expected: hanya `model/ContentType.kt` (jika belum di-commit) dan tidak ada `ParsersBundleImpl.kt`.

- [ ] **Step 4: Tulis ringkasan**

Laporkan:
- jumlah file baru ditambahkan,
- jumlah file lama diperbarui,
- file Yomito yang dipertahankan,
- status build.

- [ ] **Step 5: Commit final (jika ada sisa perubahan)**

```bash
git add -A
git commit -m "chore: finalize upstream parser sync"
```
