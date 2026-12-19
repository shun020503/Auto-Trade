package com.example.mybot.architecture

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Automated Clean Architecture & Feature-Isolation Static Boundary Guard.
 *
 * Scans EVERY production `.kt` and `.xml` file from disk to mathematically enforce:
 * 1. ZERO cross-feature imports (`feature/<A>` NEVER imports `com.example.mybot.feature.<B>` where A != B).
 * 2. ZERO `com.example.mybot.feature.*` imports inside `MainActivity.kt`.
 * 3. ZERO `android.*` imports inside `core/contracts/TradingDomainContracts.kt` and ALL `feature/<name>/domain/` files.
 * 4. ZERO `TODO` / `FIXME` markers and ZERO empty silent `catch (...) {}` blocks in production `.kt`.
 * 5. ZERO hardcoded secrets or LAN IPs (`192.168.`, `AIza`, `AKIA`, hardcoded `apiKey`/`apiSecret`) in `.kt` & `.xml`.
 * 6. ZERO remaining legacy strangler-fig packages (`analysis/`, `data/`, `domain/`, `engine/`, `ui/`).
 */
class CleanArchitectureBoundaryTest {

    private fun resolveAppMainDir(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val candidates = listOf(
            File(cwd, "src/main"),
            File(cwd, "app/src/main"),
            File(cwd.parentFile ?: cwd, "app/src/main")
        )
        return candidates.firstOrNull { it.exists() && it.isDirectory }
            ?: error("Unable to locate app/src/main from working directory: ${cwd.absolutePath}")
    }

    private fun javaRoot(): File = File(resolveAppMainDir(), "java/com/example/mybot")

    private fun allProductionKtFiles(): List<File> {
        val root = javaRoot()
        assertTrue("Expected source root to exist: ${root.absolutePath}", root.exists())
        val files = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.absolutePath }
            .toList()
        assertTrue("Expected non-empty production Kotlin file set", files.size >= 50)
        return files
    }

    private fun allProductionXmlFiles(): List<File> {
        val mainDir = resolveAppMainDir()
        val files = mutableListOf<File>()
        val manifest = File(mainDir, "AndroidManifest.xml")
        if (manifest.exists()) files.add(manifest)
        val resDir = File(mainDir, "res")
        if (resDir.exists()) {
            resDir.walkTopDown()
                .filter { it.isFile && it.extension == "xml" }
                .sortedBy { it.absolutePath }
                .forEach { files.add(it) }
        }
        assertTrue("Expected production XML files to exist", files.isNotEmpty())
        return files
    }

    @Test
    fun zeroLegacyStranglerPackagesRemain() {
        val root = javaRoot()
        val legacyPackages = listOf("analysis", "data", "domain", "engine", "ui")
        val remaining = legacyPackages.filter { File(root, it).exists() }
        assertTrue(
            "Legacy packages must be completely removed, but found: $remaining",
            remaining.isEmpty()
        )
    }

    @Test
    fun zeroCrossFeatureImportsAcrossAllFeatures() {
        val root = javaRoot()
        val featureImportRegex = Regex("""^\s*import\s+com\.example\.mybot\.feature\.([a-zA-Z0-9_]+)\.""")
        val violations = mutableListOf<String>()

        for (file in allProductionKtFiles()) {
            val rel = file.relativeTo(root).path.replace('\\', '/')
            if (!rel.startsWith("feature/")) continue
            val ownerFeature = rel.removePrefix("feature/").substringBefore('/')

            file.readLines().forEachIndexed { idx, line ->
                val match = featureImportRegex.find(line)
                if (match != null) {
                    val importedFeature = match.groupValues[1]
                    if (importedFeature != ownerFeature) {
                        violations.add("$rel:${idx + 1} imports feature.$importedFeature -> ${line.trim()}")
                    }
                }
            }
        }

        assertTrue(
            "Cross-feature import boundary violated (${violations.size}):\n${violations.joinToString("\n")}",
            violations.isEmpty()
        )
    }

    @Test
    fun zeroFeatureImportsInsideMainActivity() {
        val mainActivity = File(javaRoot(), "MainActivity.kt")
        assertTrue("MainActivity.kt must exist", mainActivity.exists())

        val violations = mainActivity.readLines().mapIndexedNotNull { idx, line ->
            if (line.trimStart().startsWith("import com.example.mybot.feature.")) {
                "MainActivity.kt:${idx + 1} -> ${line.trim()}"
            } else {
                null
            }
        }

        assertTrue(
            "MainActivity must depend ONLY on core/* contracts (zero feature.* imports):\n${violations.joinToString("\n")}",
            violations.isEmpty()
        )
    }

    @Test
    fun zeroAndroidImportsInDomainContractsAndAllFeatureDomainLayers() {
        val root = javaRoot()
        val contractsFile = File(root, "core/contracts/TradingDomainContracts.kt")
        assertTrue("TradingDomainContracts.kt must exist", contractsFile.exists())

        val domainFiles = mutableListOf(contractsFile)
        allProductionKtFiles()
            .filter { file ->
                val rel = file.relativeTo(root).path.replace('\\', '/')
                rel.matches(Regex("""^feature/[^/]+/domain/.*\.kt$"""))
            }
            .forEach { domainFiles.add(it) }

        assertTrue("Expected domain files across features", domainFiles.size >= 15)

        val violations = mutableListOf<String>()
        for (file in domainFiles) {
            val rel = file.relativeTo(root).path.replace('\\', '/')
            file.readLines().forEachIndexed { idx, line ->
                if (line.trimStart().startsWith("import android.")) {
                    violations.add("$rel:${idx + 1} -> ${line.trim()}")
                }
            }
        }

        assertTrue(
            "Pure-Kotlin domain layer must NEVER import android.*:\n${violations.joinToString("\n")}",
            violations.isEmpty()
        )
    }

    @Test
    fun zeroTodoFixmeAndZeroEmptySilentCatchBlocksInProductionCode() {
        val root = javaRoot()
        val todoRegex = Regex("""\b(TODO|FIXME)\b""")
        val emptyCatchRegex = Regex("""catch\s*\([^)]*\)\s*\{\s*\}""")
        val violations = mutableListOf<String>()

        for (file in allProductionKtFiles()) {
            val rel = file.relativeTo(root).path.replace('\\', '/')
            val content = file.readText()
            file.readLines().forEachIndexed { idx, line ->
                if (todoRegex.containsMatchIn(line)) {
                    violations.add("TODO/FIXME at $rel:${idx + 1} -> ${line.trim()}")
                }
            }
            emptyCatchRegex.findAll(content).forEach { match ->
                violations.add("Empty silent catch in $rel -> ${match.value}")
            }
        }

        assertTrue(
            "Production code must contain zero TODO/FIXME and zero empty silent catch blocks:\n${violations.joinToString("\n")}",
            violations.isEmpty()
        )
    }

    @Test
    fun zeroHardcodedSecretsOrPrivateLanIpsInKotlinAndXml() {
        val mainDir = resolveAppMainDir()
        val secretPatterns = listOf(
            "Private LAN IP (192.168.x.x)" to Regex("""192\.168\."""),
            "Google API Key prefix (AIza)" to Regex("""AIza[0-9A-Za-z_\-]{10,}"""),
            "AWS Access Key prefix (AKIA)" to Regex("""AKIA[0-9A-Z]{16}"""),
            "Hardcoded apiKey literal" to Regex("""\bapiKey\s*=\s*"[^"]+""""),
            "Hardcoded apiSecret literal" to Regex("""\bapiSecret\s*=\s*"[^"]+"""")
        )

        val scanTargets = allProductionKtFiles() + allProductionXmlFiles()
        val violations = mutableListOf<String>()

        for (file in scanTargets) {
            val rel = file.relativeTo(mainDir).path.replace('\\', '/')
            file.readLines().forEachIndexed { idx, line ->
                for ((label, regex) in secretPatterns) {
                    if (regex.containsMatchIn(line)) {
                        violations.add("$label at $rel:${idx + 1}")
                    }
                }
            }
        }

        assertTrue(
            "Hardcoded secrets or private IPs detected in production sources:\n${violations.joinToString("\n")}",
            violations.isEmpty()
        )
    }
}
