package com.hyperos.fcm.patcher.test;

import com.android.tools.smali.dexlib2.AccessFlags;
import com.android.tools.smali.dexlib2.DexFileFactory;
import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MultiDexContainer;
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.HatLiteralInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.Instruction;
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.SwitchElement;
import com.android.tools.smali.dexlib2.iface.instruction.SwitchPayload;
import com.android.tools.smali.dexlib2.iface.instruction.ThreeRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.WideLiteralInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.formats.ArrayPayload;
import com.android.tools.smali.dexlib2.iface.reference.FieldReference;
import com.android.tools.smali.dexlib2.iface.reference.MethodReference;
import com.android.tools.smali.dexlib2.iface.reference.Reference;
import com.android.tools.smali.dexlib2.iface.reference.StringReference;
import com.hyperos.fcm.patcher.common.DexUtils;
import com.hyperos.fcm.patcher.common.LinkageVerifier;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Automated Multi-ROM Integration Test Runner for XNotifyFix Bytecode Patcher.
 * Verifies patcher execution, transactional commit, 4-byte DEX alignment,
 * bytecode linkage & register safety (with ported-ROM stock duplicate tolerance),
 * patch_report.json vector statuses, and semantic hook invariants across all vectors
 * (V1-V5, V7, V8 non-regression, V9, V14, V17-V21, playSound stock parity, and isGmsApp).
 */
public class PatcherIntegrationTest {

    public static class TestResult {
        public String archetypeId;
        public boolean patchSuccess;
        public boolean dex4ByteAligned;
        public boolean linkageVerified;
        public boolean semanticVerified;
        public String details = "";

        public boolean isAllPassed() {
            return patchSuccess && dex4ByteAligned && linkageVerified && semanticVerified;
        }
    }

    public static void main(String[] args) {
        System.out.println("=================================================");
        System.out.println("  XNotifyFix Multi-ROM Automated Test Suite      ");
        System.out.println("=================================================");

        String fixturesPath = args.length > 0 ? args[0] : "tests/fixtures";
        String patcherJarPath = args.length > 1 ? args[1] : "module/tools/patcher.jar";
        String outDirPath = args.length > 2 ? args[2]
            : new File(System.getProperty("java.io.tmpdir"), "fcm_test_runs").getPath();

        File fixturesDir = new File(fixturesPath);
        File patcherJar = new File(patcherJarPath);
        File outBaseDir = new File(outDirPath);
        outBaseDir.mkdirs();

        List<File> targetFixtureDirs = new ArrayList<>();
        if (fixturesDir.exists() && fixturesDir.isDirectory()) {
            discoverFixturesRecursively(fixturesDir, targetFixtureDirs);
        }

        if (targetFixtureDirs.isEmpty()) {
            System.err.println("[!] No test fixture directories found in " + fixturesDir.getAbsolutePath());
            System.exit(1);
        }

        System.out.println("[*] Discovered " + targetFixtureDirs.size() + " versioned test fixture ROM(s) to verify.");
        List<TestResult> results = new ArrayList<>();

        for (File fixDir : targetFixtureDirs) {
            String fixtureName = fixturesDir.exists() && fixDir.getAbsolutePath().startsWith(fixturesDir.getAbsolutePath()) ?
                fixDir.getAbsolutePath().substring(fixturesDir.getAbsolutePath().length()).replaceAll("^[\\\\/]+", "") :
                fixDir.getName();
            if (fixtureName.isEmpty()) {
                fixtureName = fixDir.getName();
            }

            File servicesSrc = new File(fixDir, "services.jar");
            File miuiServicesSrc = new File(fixDir, "miui-services.jar");

            if (!servicesSrc.exists() || !miuiServicesSrc.exists()) {
                continue;
            }

            System.out.println("-------------------------------------------------");
            System.out.println(">>> TESTING FIXTURE: " + fixtureName + " <<<");
            String safeOutName = fixtureName.replaceAll("[^a-zA-Z0-9_.-]", "_");
            File stageOut = new File(outBaseDir, "stage_" + safeOutName);
            stageOut.mkdirs();

            TestResult tr = runFixtureTest(fixtureName, servicesSrc, miuiServicesSrc, patcherJar, stageOut);
            results.add(tr);
        }

        // Summary Report
        System.out.println("\n=================================================");
        System.out.println("             INTEGRATION TEST REPORT             ");
        System.out.println("=================================================");
        int passed = 0;
        int failed = 0;

        for (TestResult tr : results) {
            String status = tr.isAllPassed() ? "[PASS ✓]" : "[FAIL ✗]";
            if (tr.isAllPassed()) passed++; else failed++;

            System.out.println(String.format("%-10s %-32s | Aligned: %s | Linkage: %s | Semantics: %s",
                status, tr.archetypeId,
                tr.dex4ByteAligned ? "YES" : "NO",
                tr.linkageVerified ? "PASS" : "FAIL",
                tr.semanticVerified ? "PASS" : "FAIL"));

            if (!tr.isAllPassed()) {
                System.err.println("   -> Failure details: " + tr.details);
            }
        }

        System.out.println("=================================================");
        System.out.println(" Total: " + results.size() + " | Passed: " + passed + " | Failed: " + failed);
        System.out.println("=================================================");

        if (failed > 0) {
            System.exit(1);
        }
        System.exit(0);
    }

    private static String resolveJavaExecutable() {
        String javaHome = System.getProperty("java.home");
        if (javaHome != null && !javaHome.isEmpty()) {
            File binDir = new File(javaHome, "bin");
            File javaExe = new File(binDir, "java.exe");
            if (javaExe.isFile()) {
                return javaExe.getAbsolutePath();
            }
            File javaBin = new File(binDir, "java");
            if (javaBin.isFile()) {
                return javaBin.getAbsolutePath();
            }
        }
        return "java";
    }

    private static void discoverFixturesRecursively(File dir, List<File> accumulator) {
        if (dir == null || !dir.exists() || !dir.isDirectory()) return;
        File s = new File(dir, "services.jar");
        File m = new File(dir, "miui-services.jar");
        if (s.exists() && m.exists()) {
            accumulator.add(dir);
            return;
        }
        File[] children = dir.listFiles();
        if (children != null) {
            Arrays.sort(children);
            for (File c : children) {
                if (c.isDirectory()) {
                    discoverFixturesRecursively(c, accumulator);
                }
            }
        }
    }

    private static String extractJsonString(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        return m.find() ? m.group(1).trim() : null;
    }

    private static String extractJsonIntOrString(String json, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"?([0-9]+)\"?").matcher(json);
        return m.find() ? m.group(1).trim() : null;
    }

    private static String extractVectorStatus(String reportJson, String vectorKey) {
        Matcher m = Pattern.compile(
            "\"" + Pattern.quote(vectorKey) + "\"\\s*:\\s*\\{[^}]*\"status\"\\s*:\\s*\"([^\"]+)\"")
            .matcher(reportJson);
        return m.find() ? m.group(1).trim() : null;
    }

    private static String normalizeOsArg(String rawOs, int sdk) {
        if (rawOs != null && !rawOs.isEmpty()) {
            String lower = rawOs.toLowerCase(Locale.ROOT);
            if (lower.startsWith("miui")) return "miui14";
            if (lower.startsWith("hyperos")) return "hyperos";
        }
        return sdk == 33 ? "miui14" : "hyperos";
    }

    private static TestResult runFixtureTest(String archetypeId, File servicesSrc, File miuiServicesSrc, File patcherJar, File stageOut) {
        TestResult tr = new TestResult();
        tr.archetypeId = archetypeId;

        try {
            // Infer fallback OS profile from directory path, then override with version.json
            String osArg = "hyperos";
            String regionArg = "cn";
            String sdkArg = "36";

            if (archetypeId.contains("V14") || archetypeId.contains("TKUMIXM")) {
                osArg = "miui14";
                regionArg = "global";
                sdkArg = "33";
            } else if (archetypeId.contains("OS4") || archetypeId.contains("hyperos4")) {
                osArg = "hyperos";
                regionArg = "cn";
                sdkArg = "37";
            }

            File versionMeta = new File(servicesSrc.getParentFile(), "version.json");
            if (versionMeta.exists()) {
                String meta = new String(java.nio.file.Files.readAllBytes(versionMeta.toPath()), StandardCharsets.UTF_8).trim();
                if (!meta.startsWith("{") || !meta.endsWith("}")) {
                    tr.patchSuccess = false;
                    tr.details += "Corrupt version.json (not a JSON object): " + versionMeta.getAbsolutePath() + ". ";
                    return tr;
                }
                String metaSdk = extractJsonIntOrString(meta, "sdk");
                String metaOs = extractJsonString(meta, "os");
                String metaRegion = extractJsonString(meta, "region");
                if (metaSdk == null && metaOs == null && metaRegion == null) {
                    tr.patchSuccess = false;
                    tr.details += "Corrupt version.json (missing sdk/os/region fields): " + versionMeta.getAbsolutePath() + ". ";
                    return tr;
                }

                if (metaSdk != null && !metaSdk.isEmpty()) {
                    sdkArg = metaSdk;
                }
                int parsedSdk;
                try {
                    parsedSdk = Integer.parseInt(sdkArg);
                } catch (NumberFormatException nfe) {
                    tr.patchSuccess = false;
                    tr.details += "Invalid sdk value in version.json: '" + sdkArg + "'. ";
                    return tr;
                }

                if (metaOs != null && !metaOs.isEmpty()) {
                    osArg = normalizeOsArg(metaOs, parsedSdk);
                } else if (metaSdk != null) {
                    osArg = parsedSdk == 33 ? "miui14" : "hyperos";
                }

                if (metaRegion != null && !metaRegion.isEmpty()) {
                    regionArg = metaRegion.toLowerCase(Locale.ROOT);
                }
            }

            int sdkInt = Integer.parseInt(sdkArg);
            boolean isHyperos = "hyperos".equalsIgnoreCase(osArg) || sdkInt >= 34;

            // Execute patcher via current JVM's java binary
            List<String> cmd = new ArrayList<>();
            cmd.add(resolveJavaExecutable());
            cmd.add("-cp");
            cmd.add(System.getProperty("java.class.path"));
            cmd.add("com.hyperos.fcm.patcher.Main");
            cmd.add("--services"); cmd.add(servicesSrc.getAbsolutePath());
            cmd.add("--miui-services"); cmd.add(miuiServicesSrc.getAbsolutePath());
            cmd.add("--out-dir"); cmd.add(stageOut.getAbsolutePath());
            cmd.add("--patcher"); cmd.add(patcherJar.getAbsolutePath());
            cmd.add("--os"); cmd.add(osArg);
            cmd.add("--region"); cmd.add(regionArg);
            cmd.add("--sdk"); cmd.add(sdkArg);

            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.inheritIO();
            Process proc = pb.start();
            int exitCode = proc.waitFor();

            if (exitCode != 0) {
                tr.patchSuccess = false;
                tr.details += "Patcher rejected transaction (exit code " + exitCode + "). ";
                return tr;
            }
            tr.patchSuccess = true;

            File patchedServices = new File(stageOut, "services.jar");
            File patchedMiuiServices = new File(stageOut, "miui-services.jar");
            File patchReport = new File(stageOut, "patch_report.json");

            if (!patchedServices.exists() || !patchedMiuiServices.exists()) {
                tr.patchSuccess = false;
                tr.details += "Output JARs missing. ";
                return tr;
            }
            if (!patchReport.exists() || patchReport.length() == 0) {
                tr.patchSuccess = false;
                tr.details += "patch_report.json missing or empty. ";
                return tr;
            }
            String reportJson = new String(java.nio.file.Files.readAllBytes(patchReport.toPath()), StandardCharsets.UTF_8).trim();
            if (!reportJson.startsWith("{") || !reportJson.endsWith("}")
                    || !reportJson.contains("\"strategy\"")
                    || !reportJson.contains("\"vectors\"")) {
                tr.patchSuccess = false;
                tr.details += "patch_report.json malformed or missing required envelope keys. ";
                return tr;
            }
            String[] allReportVectors = { "v1", "v2", "v3", "v4", "v5", "v7", "v8", "v9", "v14", "v18", "v19", "v20", "v21" };
            for (String vk : allReportVectors) {
                String st = extractVectorStatus(reportJson, vk);
                if (st == null || (!"pass".equals(st) && !"skip".equals(st) && !"disabled".equals(st))) {
                    tr.patchSuccess = false;
                    tr.details += "patch_report.json missing or invalid status for " + vk + " (" + st + "). ";
                    return tr;
                }
            }
            String[] mandatoryPassVectors = isHyperos
                ? new String[] { "v1", "v2", "v3", "v4", "v18", "v19" }
                : new String[] { "v1", "v2", "v4" };
            for (String vk : mandatoryPassVectors) {
                String st = extractVectorStatus(reportJson, vk);
                if (!"pass".equals(st)) {
                    tr.patchSuccess = false;
                    tr.details += "patch_report.json expected " + vk + " status=pass, got '" + st + "'. ";
                    return tr;
                }
            }
            // Side hooks are optional for users, but on a ROM we test against none of them may drop unnoticed.
            if (reportJson.toLowerCase(java.util.Locale.ROOT).contains("not hooked")) {
                tr.patchSuccess = false;
                tr.details += "patch_report.json lists a hook that was not applied: " + reportJson + " ";
                return tr;
            }
            if (isHyperos) {
                String v8Status = extractVectorStatus(reportJson, "v8");
                if (!"disabled".equals(v8Status)) {
                    tr.patchSuccess = false;
                    tr.details += "patch_report.json expected v8 status=disabled on HyperOS, got '" + v8Status + "'. ";
                    return tr;
                }
            }

            // Verify 4-Byte DEX Offset Alignment & Uncompressed Storage in ZIP
            tr.dex4ByteAligned = checkZipDexAlignment(patchedServices) && checkZipDexAlignment(patchedMiuiServices);
            if (!tr.dex4ByteAligned) {
                tr.details += "DEX alignment/storage check failed (SIGBUS risk on ART). ";
            }

            // Verify Bytecode Linkage, Register Bounds, Stock-Aware Duplicate Classes, and 64K Tables
            tr.linkageVerified = LinkageVerifier.verifyJarLinkage(patchedServices, "Lcom/android/server/am/FcmWakeFilter", servicesSrc) &&
                                 LinkageVerifier.verifyJarLinkage(patchedMiuiServices, "Lcom/android/server/am/FcmWakeFilter", miuiServicesSrc);
            if (!tr.linkageVerified) {
                tr.details += "Bytecode linkage/structural integrity check failed. ";
            }

            // Verify Semantic Vector Hook Invariants (with stock JARs and report cross-check)
            tr.semanticVerified = verifySemanticInvariants(
                patchedServices, servicesSrc, patchedMiuiServices, miuiServicesSrc, reportJson, isHyperos, tr);
            if (!tr.semanticVerified) {
                tr.details += "Semantic vector verification failed. ";
            }

        } catch (Exception e) {
            tr.patchSuccess = false;
            tr.details += "Exception during test: " + e.getMessage() + " ";
        }

        return tr;
    }

    /** Returns DEX entry names ordered by ART load precedence (classes.dex, classes2.dex, ...). */
    private static List<String> orderedDexEntries(MultiDexContainer<? extends DexBackedDexFile> container) throws IOException {
        List<String> names = new ArrayList<>(container.getDexEntryNames());
        names.sort((a, b) -> {
            int ia = DexUtils.parseDexIndex(a);
            int ib = DexUtils.parseDexIndex(b);
            return ia != ib ? Integer.compare(ia, ib) : a.compareTo(b);
        });
        return names;
    }

    /** Loads the active (lowest-index DEX) ClassDef for each requested type from a Multi-DEX JAR. */
    private static Map<String, ClassDef> loadActiveClasses(File jarFile, Set<String> wantedTypes) throws IOException {
        Map<String, ClassDef> result = new HashMap<>();
        if (jarFile == null || !jarFile.exists()) return result;
        MultiDexContainer<? extends DexBackedDexFile> container = DexFileFactory.loadDexContainer(jarFile, null);
        for (String entry : orderedDexEntries(container)) {
            DexBackedDexFile df = container.getEntry(entry).getDexFile();
            for (ClassDef cd : df.getClasses()) {
                String type = cd.getType();
                if (wantedTypes.contains(type) && !result.containsKey(type)) {
                    result.put(type, cd);
                }
            }
        }
        return result;
    }

    private static String methodKey(Method m) {
        StringBuilder sb = new StringBuilder();
        sb.append(m.getName()).append('(');
        for (CharSequence pt : m.getParameterTypes()) {
            sb.append(pt);
        }
        sb.append(')').append(m.getReturnType());
        return sb.toString();
    }

    private static Method findMatchingMethod(ClassDef cd, Method target) {
        if (cd == null || target == null) return null;
        String key = methodKey(target);
        for (Method m : cd.getMethods()) {
            if (key.equals(methodKey(m))) {
                return m;
            }
        }
        return null;
    }

    private static boolean readsIsInternationalBuild(Method m) {
        return findIsInternationalBuildRead(m) != null;
    }

    /** Returns {@code [instructionIndex, registerA]} of the first Build.IS_INTERNATIONAL_BUILD read, or {@code null}. */
    private static int[] findIsInternationalBuildRead(Method m) {
        if (m == null || m.getImplementation() == null) return null;
        int idx = 0;
        for (Instruction ins : m.getImplementation().getInstructions()) {
            if (ins.getOpcode() == Opcode.SGET_BOOLEAN
                    && ins instanceof ReferenceInstruction
                    && ins instanceof OneRegisterInstruction) {
                Reference ref = ((ReferenceInstruction) ins).getReference();
                if (ref instanceof FieldReference) {
                    FieldReference fr = (FieldReference) ref;
                    if ("IS_INTERNATIONAL_BUILD".equals(fr.getName()) && fr.getDefiningClass().contains("Build")) {
                        return new int[] { idx, ((OneRegisterInstruction) ins).getRegisterA() };
                    }
                }
            }
            idx++;
        }
        return null;
    }

    /** Verifies that {@code patched} replaced the stock {@code sget-boolean vR, IS_INTERNATIONAL_BUILD} at {@code idx} with const 1. */
    private static boolean replacedIntlReadWithLiteralOne(Method stock, Method patched) {
        int[] stockSite = findIsInternationalBuildRead(stock);
        if (stockSite == null || patched == null || patched.getImplementation() == null) {
            return false;
        }
        if (readsIsInternationalBuild(patched)) {
            return false;
        }
        int targetIdx = stockSite[0];
        int targetReg = stockSite[1];
        int idx = 0;
        for (Instruction ins : patched.getImplementation().getInstructions()) {
            if (idx == targetIdx) {
                return (ins.getOpcode() == Opcode.CONST_4 || ins.getOpcode() == Opcode.CONST_16)
                    && ins instanceof OneRegisterInstruction
                    && ((OneRegisterInstruction) ins).getRegisterA() == targetReg
                    && ins instanceof NarrowLiteralInstruction
                    && ((NarrowLiteralInstruction) ins).getNarrowLiteral() == 1;
            }
            idx++;
        }
        return false;
    }

    private static boolean containsString(Method m, String value) {
        if (m == null || m.getImplementation() == null) return false;
        for (Instruction ins : m.getImplementation().getInstructions()) {
            if (ins instanceof ReferenceInstruction) {
                Reference ref = ((ReferenceInstruction) ins).getReference();
                if (ref instanceof StringReference && value.equals(((StringReference) ref).getString())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static int countFcmFilterCalls(Method m, String... methodNames) {
        if (m == null || m.getImplementation() == null) return 0;
        Set<String> allowed = new HashSet<>(Arrays.asList(methodNames));
        int count = 0;
        for (Instruction ins : m.getImplementation().getInstructions()) {
            if (ins instanceof ReferenceInstruction) {
                Reference ref = ((ReferenceInstruction) ins).getReference();
                if (ref instanceof MethodReference) {
                    MethodReference mr = (MethodReference) ref;
                    if ("Lcom/android/server/am/FcmWakeFilter;".equals(mr.getDefiningClass())
                            && (allowed.isEmpty() || allowed.contains(mr.getName()))) {
                        count++;
                    }
                }
            }
        }
        return count;
    }

    private static boolean callsFcmFilter(Method m, String... methodNames) {
        return countFcmFilterCalls(m, methodNames) > 0;
    }

    private static List<String> invokedMethodNames(Method m) {
        List<String> names = new ArrayList<>();
        for (Instruction ins : m.getImplementation().getInstructions()) {
            if (ins instanceof ReferenceInstruction && ((ReferenceInstruction) ins).getReference() instanceof MethodReference) {
                names.add(((MethodReference) ((ReferenceInstruction) ins).getReference()).getName());
            }
        }
        return names;
    }

    private static int countFcmFilterCallsWithParamCount(Method m, String methodName, int paramCount, String firstParamType) {
        if (m == null || m.getImplementation() == null) return 0;
        int count = 0;
        for (Instruction ins : m.getImplementation().getInstructions()) {
            if (ins instanceof ReferenceInstruction) {
                Reference ref = ((ReferenceInstruction) ins).getReference();
                if (ref instanceof MethodReference) {
                    MethodReference mr = (MethodReference) ref;
                    if ("Lcom/android/server/am/FcmWakeFilter;".equals(mr.getDefiningClass())
                            && methodName.equals(mr.getName())
                            && mr.getParameterTypes().size() == paramCount
                            && (firstParamType == null
                                || (paramCount > 0 && firstParamType.equals(mr.getParameterTypes().get(0).toString())))) {
                        count++;
                    }
                }
            }
        }
        return count;
    }

    /**
     * Produces a canonical signature of a method's bytecode including register count,
     * every opcode, register operands, literals, symbolic references, branch offsets, and payloads.
     * Any literal change (e.g. {@code const/4 v0, 1} -> {@code const/4 v0, 0}) changes the signature.
     */
    private static List<String> methodBytecodeSignature(Method m) {
        List<String> sig = new ArrayList<>();
        if (m == null || m.getImplementation() == null) return sig;
        sig.add("regs=" + m.getImplementation().getRegisterCount());
        for (Instruction ins : m.getImplementation().getInstructions()) {
            StringBuilder sb = new StringBuilder(ins.getOpcode().name);
            if (ins instanceof FiveRegisterInstruction) {
                FiveRegisterInstruction f = (FiveRegisterInstruction) ins;
                int rc = f.getRegisterCount();
                sb.append(" regs=[");
                if (rc >= 1) sb.append(f.getRegisterC());
                if (rc >= 2) sb.append(',').append(f.getRegisterD());
                if (rc >= 3) sb.append(',').append(f.getRegisterE());
                if (rc >= 4) sb.append(',').append(f.getRegisterF());
                if (rc >= 5) sb.append(',').append(f.getRegisterG());
                sb.append(']');
            } else if (ins instanceof RegisterRangeInstruction) {
                RegisterRangeInstruction r = (RegisterRangeInstruction) ins;
                sb.append(" range=").append(r.getStartRegister()).append('+').append(r.getRegisterCount());
            } else if (ins instanceof ThreeRegisterInstruction) {
                ThreeRegisterInstruction t = (ThreeRegisterInstruction) ins;
                sb.append(" r=").append(t.getRegisterA()).append(',').append(t.getRegisterB()).append(',').append(t.getRegisterC());
            } else if (ins instanceof TwoRegisterInstruction) {
                TwoRegisterInstruction t = (TwoRegisterInstruction) ins;
                sb.append(" r=").append(t.getRegisterA()).append(',').append(t.getRegisterB());
            } else if (ins instanceof OneRegisterInstruction) {
                sb.append(" r=").append(((OneRegisterInstruction) ins).getRegisterA());
            }

            if (ins instanceof WideLiteralInstruction) {
                sb.append(" litW=").append(((WideLiteralInstruction) ins).getWideLiteral());
            } else if (ins instanceof HatLiteralInstruction) {
                sb.append(" litH=").append(((HatLiteralInstruction) ins).getHatLiteral());
            } else if (ins instanceof NarrowLiteralInstruction) {
                sb.append(" lit=").append(((NarrowLiteralInstruction) ins).getNarrowLiteral());
            }

            if (ins instanceof ReferenceInstruction) {
                sb.append(" ref=").append(((ReferenceInstruction) ins).getReference());
            }
            if (ins instanceof OffsetInstruction) {
                sb.append(" off=").append(((OffsetInstruction) ins).getCodeOffset());
            }
            if (ins instanceof SwitchPayload) {
                sb.append(" sw=[");
                for (SwitchElement se : ((SwitchPayload) ins).getSwitchElements()) {
                    sb.append(se.getKey()).append("->").append(se.getOffset()).append(';');
                }
                sb.append(']');
            }
            if (ins instanceof ArrayPayload) {
                ArrayPayload ap = (ArrayPayload) ins;
                sb.append(" arr(w=").append(ap.getElementWidth()).append(")=").append(ap.getArrayElements());
            }
            sig.add(sb.toString());
        }
        return sig;
    }

    private static boolean hasWrappableGroupSite(Method m) {
        if (m == null || m.getImplementation() == null) return false;
        List<Instruction> insns = new ArrayList<>();
        for (Instruction ins : m.getImplementation().getInstructions()) insns.add(ins);
        for (int i = 0; i + 1 < insns.size(); i++) {
            Instruction ins = insns.get(i);
            if (!(ins instanceof ReferenceInstruction)) continue;
            if (!(ins instanceof FiveRegisterInstruction) && !(ins instanceof RegisterRangeInstruction)) continue;
            Reference ref = ((ReferenceInstruction) ins).getReference();
            if (!(ref instanceof MethodReference)) continue;
            MethodReference mr = (MethodReference) ref;
            Instruction next = insns.get(i + 1);
            if (next.getOpcode() != Opcode.MOVE_RESULT || !(next instanceof OneRegisterInstruction)) continue;
            int resReg = ((OneRegisterInstruction) next).getRegisterA();
            if (resReg >= 0 && resReg < 256
                    && "suppressAlertingDueToGrouping".equals(mr.getName())
                    && "Z".equals(mr.getReturnType())
                    && mr.getParameterTypes().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasWrappableRateLimitSite(Method m) {
        if (m == null || m.getImplementation() == null) return false;
        List<Instruction> insns = new ArrayList<>();
        for (Instruction ins : m.getImplementation().getInstructions()) insns.add(ins);
        for (int i = 0; i + 1 < insns.size(); i++) {
            Instruction ins = insns.get(i);
            boolean is35c = ins instanceof FiveRegisterInstruction;
            boolean is3rc = ins instanceof RegisterRangeInstruction;
            if ((!is35c && !is3rc) || !(ins instanceof ReferenceInstruction)) continue;
            Reference ref = ((ReferenceInstruction) ins).getReference();
            if (!(ref instanceof MethodReference)) continue;
            MethodReference mr = (MethodReference) ref;
            Instruction next = insns.get(i + 1);
            if (next.getOpcode() != Opcode.MOVE_RESULT || !(next instanceof OneRegisterInstruction)) continue;
            int resReg = ((OneRegisterInstruction) next).getRegisterA();
            if (resReg < 0 || resReg >= 256) continue;
            if ("isAlertRateLimited".equals(mr.getName())
                    && "Z".equals(mr.getReturnType())
                    && mr.getParameterTypes().size() == 1
                    && "Ljava/lang/String;".equals(mr.getParameterTypes().get(0).toString())) {
                int regCount = is35c ? ((FiveRegisterInstruction) ins).getRegisterCount() : ((RegisterRangeInstruction) ins).getRegisterCount();
                int pkgReg = is35c ? ((FiveRegisterInstruction) ins).getRegisterD() : (((RegisterRangeInstruction) ins).getStartRegister() + 1);
                if (regCount == 2 && resReg != pkgReg
                        && ((resReg < 16 && pkgReg < 16) || (pkgReg == resReg + 1))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasAlarmPackageField(ClassDef cd) {
        if (cd == null) return false;
        for (Method m : cd.getMethods()) {
            if (m.getImplementation() == null) continue;
            for (Instruction ins : m.getImplementation().getInstructions()) {
                if (ins.getOpcode() != Opcode.IGET_OBJECT || !(ins instanceof ReferenceInstruction)) continue;
                Reference ref = ((ReferenceInstruction) ins).getReference();
                if (ref instanceof FieldReference) {
                    FieldReference fr = (FieldReference) ref;
                    if ("Lcom/android/server/alarm/Alarm;".equals(fr.getDefiningClass())
                            && "Ljava/lang/String;".equals(fr.getType())
                            && ("sourcePackage".equals(fr.getName()) || "packageName".equals(fr.getName()))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isEligibleAlarmExemptTarget(Method stockMethod) {
        if (stockMethod == null || !"Z".equals(stockMethod.getReturnType()) || stockMethod.getImplementation() == null) {
            return false;
        }
        int alarmIdx = -1;
        List<? extends CharSequence> params = stockMethod.getParameterTypes();
        for (int i = 0; i < params.size(); i++) {
            if ("Lcom/android/server/alarm/Alarm;".equals(params.get(i).toString())) {
                alarmIdx = i;
                break;
            }
        }
        if (alarmIdx < 0) return false;
        MutableMethodImplementation mut = new MutableMethodImplementation(stockMethod.getImplementation());
        int totalRegs = mut.getRegisterCount();
        int locals = totalRegs - DexUtils.paramRegCount(stockMethod);
        int alarmReg = DexUtils.paramRegister(stockMethod, totalRegs, alarmIdx);
        return locals >= 1 && alarmReg >= 0 && !DexUtils.isInsideTryBlock(mut, 0);
    }

    private static boolean isEligibleUnfoldTarget(Method m) {
        if (m.getImplementation() == null || !"Z".equals(m.getReturnType())) return false;
        String name = m.getName();
        if (!("isFoldNotification".equals(name) || "shouldFoldNotification".equals(name)
                || "isNeedFold".equals(name) || "shouldFold".equals(name)
                || "isUnimportantNotification".equals(name) || "isUnimportant".equals(name)
                || "canFold".equals(name))) {
            return false;
        }
        int strCount = 0;
        boolean hasSbnOrRec = false;
        int paramRegs = AccessFlags.STATIC.isSet(m.getAccessFlags()) ? 0 : 1;
        for (CharSequence pt : m.getParameterTypes()) {
            String t = pt.toString();
            paramRegs += ("J".equals(t) || "D".equals(t)) ? 2 : 1;
            if ("Ljava/lang/String;".equals(t)) strCount++;
            else if ("Landroid/service/notification/StatusBarNotification;".equals(t)
                    || "Lcom/android/server/notification/NotificationRecord;".equals(t)) {
                hasSbnOrRec = true;
            }
        }
        int locals = m.getImplementation().getRegisterCount() - paramRegs;
        return locals >= 1 && (hasSbnOrRec || strCount == 1);
    }

    private static List<String> getPolicyManagerClinitSignature(ClassDef pmClass) {
        if (pmClass == null) return Collections.emptyList();
        for (Method m : pmClass.getMethods()) {
            if ("<clinit>".equals(m.getName()) && m.getImplementation() != null) {
                return methodBytecodeSignature(m);
            }
        }
        return Collections.emptyList();
    }

    private static boolean verifySemanticInvariants(File servicesJar, File stockServicesJar,
                                                    File miuiServicesJar, File stockMiuiServicesJar,
                                                    String reportJson, boolean isHyperos, TestResult tr) {
        try {
            Set<String> servicesTypes = new HashSet<>(Arrays.asList(
                "Lcom/android/server/am/BroadcastController;",
                "Lcom/android/server/am/ActivityManagerService;",
                "Lcom/android/server/notification/NotificationAttentionHelper;"));
            Set<String> miuiTypes = new HashSet<>(Arrays.asList(
                "Lcom/miui/server/greeze/GreezeManagerService;",
                "Lcom/miui/server/greeze/PolicyManager;",
                "Lcom/miui/server/greeze/AurogonFilterManager;",
                "Lcom/android/server/am/BroadcastQueueModernStubImpl;",
                "Lcom/android/server/am/BroadcastQueueImpl;",
                "Lcom/android/server/am/ActivityManagerServiceImpl;",
                "Lcom/android/server/notification/NotificationManagerServiceImpl;",
                "Lcom/android/server/notification/NotificationFilterHelper;",
                "Lcom/android/server/alarm/AlarmManagerServiceStubImpl;",
                "Lcom/android/server/am/ProcessManagerService;"));

            // Resolve only the lowest-index DEX occurrence of every class (ART classloader precedence)
            // so a shadowed unpatched copy in classes.dex can never be masked by a patched classes2.dex.
            Map<String, ClassDef> patchedServicesClasses = loadActiveClasses(servicesJar, servicesTypes);
            Map<String, ClassDef> stockServicesClasses = loadActiveClasses(stockServicesJar, servicesTypes);
            Map<String, ClassDef> patchedMiuiClasses = loadActiveClasses(miuiServicesJar, miuiTypes);
            Map<String, ClassDef> stockMiuiClasses = loadActiveClasses(stockMiuiServicesJar, miuiTypes);

            // V1: exactly ONE broadcastIntentLocked* overload calls FcmWakeFilter.applyFlags
            int v1HookedOverloads = 0;
            for (String v1ClsName : new String[] {
                    "Lcom/android/server/am/BroadcastController;",
                    "Lcom/android/server/am/ActivityManagerService;" }) {
                ClassDef cd = patchedServicesClasses.get(v1ClsName);
                if (cd == null) continue;
                for (Method m : cd.getMethods()) {
                    if (m.getName().startsWith("broadcastIntentLocked") && callsFcmFilter(m, "applyFlags")) {
                        v1HookedOverloads++;
                    }
                }
            }
            boolean foundVector1 = (v1HookedOverloads == 1);

            // V5 (separate group vs rate-limit site flags), V7, playSound stock parity, V14 services site
            boolean hasNotifAttention = false;
            boolean hasV5GroupSite = false;
            boolean foundV5Group = false;
            boolean hasV5RateSite = false;
            boolean foundV5Rate = false;
            boolean foundVector7 = false;
            String v7Mode = "none";
            boolean playSoundLeftStock = true;
            boolean hasV14ServicesTarget = false;
            boolean foundV14Services = false;

            ClassDef notifAttention = patchedServicesClasses.get("Lcom/android/server/notification/NotificationAttentionHelper;");
            ClassDef stockNotifAttention = stockServicesClasses.get("Lcom/android/server/notification/NotificationAttentionHelper;");
            if (notifAttention != null) {
                hasNotifAttention = true;
                for (Method m : notifAttention.getMethods()) {
                    if ("shouldMuteNotificationLocked".equals(m.getName()) && m.getImplementation() != null) {
                        Method stockMute = findMatchingMethod(stockNotifAttention, m);
                        Method refMute = stockMute != null ? stockMute : m;
                        if (hasWrappableGroupSite(refMute)) {
                            hasV5GroupSite = true;
                        }
                        if (hasWrappableRateLimitSite(refMute)) {
                            hasV5RateSite = true;
                        }
                        if (callsFcmFilter(m, "shouldSuppressGrouping")) {
                            foundV5Group = true;
                        }
                        if (callsFcmFilter(m, "filterAlertRateLimited")) {
                            foundV5Rate = true;
                        }
                    } else if ("buzzBeepBlinkLocked".equals(m.getName()) && m.getImplementation() != null) {
                        int totalV7 = countFcmFilterCalls(m, "shouldCancelEffectsOnUpdate");
                        int ownerCalls = 0;
                        for (String ownerCall : new String[] {
                                "shouldClearSoundOnUpdate", "shouldClearVibrationOnUpdate", "noteSoundOwner", "noteVibrationOwner" }) {
                            if (countFcmFilterCalls(m, ownerCall) == 1) ownerCalls++;
                        }
                        if (ownerCalls == 4 && totalV7 == 0) {
                            foundVector7 = true;
                            v7Mode = "owner";
                        } else if (ownerCalls > 0) {
                            v7Mode = "half-owner"; // a gate without its note would never see the looping alert
                        } else if (totalV7 >= 2) {
                            foundVector7 = true;
                            int insistent1Arg = countFcmFilterCallsWithParamCount(m, "shouldCancelEffectsOnUpdate", 1, "I");
                            int insistent2Arg = countFcmFilterCallsWithParamCount(m, "shouldCancelEffectsOnUpdate", 2, "Z");
                            int fallback1Arg = countFcmFilterCallsWithParamCount(m, "shouldCancelEffectsOnUpdate", 1, "Z");
                            if (insistent1Arg + insistent2Arg >= 2) {
                                v7Mode = "insistent";
                            } else if (fallback1Arg >= 2) {
                                v7Mode = "fallback";
                            } else {
                                v7Mode = "mixed";
                            }
                        }
                    } else if ("playSound".equals(m.getName()) && m.getImplementation() != null) {
                        // CRITICAL #1 non-regression: playSound must remain byte-for-byte stock!
                        if (callsFcmFilter(m)) {
                            playSoundLeftStock = false;
                        }
                        Method stockPlaySound = findMatchingMethod(stockNotifAttention, m);
                        if (stockPlaySound != null
                                && !methodBytecodeSignature(stockPlaySound).equals(methodBytecodeSignature(m))) {
                            playSoundLeftStock = false;
                        }
                    } else if ("isPoliteNotificationFeatureEnabled".equals(m.getName()) && m.getImplementation() != null) {
                        hasV14ServicesTarget = true;
                        if (callsFcmFilter(m, "shouldBypassAlertRateLimit")) {
                            foundV14Services = true;
                        }
                    }
                }
            }
            boolean foundVector5 = (!hasV5GroupSite || foundV5Group)
                && (!hasV5RateSite || foundV5Rate)
                && (foundV5Group || foundV5Rate);

            // V2 (separate HyperOS vs MIUI 14 checks), V3, isGmsApp
            boolean foundV2Hyperos = false;
            boolean foundV2MiuiRestrict = false;
            boolean foundV2MiuiNeedAllow = false;
            boolean foundVector3 = false;
            boolean hasIsGmsApp = false;
            boolean foundIsGmsAppStub = false;

            ClassDef greeze = patchedMiuiClasses.get("Lcom/miui/server/greeze/GreezeManagerService;");
            if (greeze != null) {
                for (Method m : greeze.getMethods()) {
                    if ("isAllowBroadcast".equals(m.getName()) && callsFcmFilter(m, "checkGreezeBroadcastAllow")) {
                        foundV2Hyperos = true;
                    } else if ("isRestrictBackgroundAction".equals(m.getName())
                            && callsFcmFilter(m, "noteGreezeCallee")
                            && callsFcmFilter(m, "clearGreezeCallee")) {
                        foundV2MiuiRestrict = true;
                    } else if ("isNeedAllowRequest".equals(m.getName())
                            && callsFcmFilter(m, "checkGreezeAllowRequest")) {
                        foundV2MiuiNeedAllow = true;
                    } else if ("triggerGMSLimitAction".equals(m.getName()) && m.getImplementation() != null) {
                        Iterator<? extends Instruction> it = m.getImplementation().getInstructions().iterator();
                        if (it.hasNext() && it.next().getOpcode() == Opcode.RETURN_VOID) {
                            foundVector3 = true;
                        }
                    } else if ("isGmsApp".equals(m.getName()) && "Z".equals(m.getReturnType())
                            && m.getImplementation() != null) {
                        hasIsGmsApp = true;
                        Iterator<? extends Instruction> it = m.getImplementation().getInstructions().iterator();
                        if (it.hasNext()) {
                            Instruction first = it.next();
                            if (first.getOpcode() == Opcode.CONST_4
                                    && first instanceof NarrowLiteralInstruction
                                    && ((NarrowLiteralInstruction) first).getNarrowLiteral() == 0
                                    && it.hasNext() && it.next().getOpcode() == Opcode.RETURN) {
                                foundIsGmsAppStub = true;
                            }
                        }
                    }
                }
            }
            boolean foundVector2 = isHyperos ? foundV2Hyperos : (foundV2MiuiRestrict && foundV2MiuiNeedAllow);

            // V9: AurogonFilterManager.filter(I, String, I)Z -> FcmWakeFilter.shouldShieldFromFreeze(pkg, policy) + mContinueReason write
            boolean hasAurogonFilter = false;
            boolean foundVector9 = false;
            ClassDef aurogon = patchedMiuiClasses.get("Lcom/miui/server/greeze/AurogonFilterManager;");
            if (aurogon != null) {
                for (Method m : aurogon.getMethods()) {
                    List<? extends CharSequence> params = m.getParameterTypes();
                    if ("filter".equals(m.getName()) && "Z".equals(m.getReturnType())
                            && params.size() == 3
                            && "I".equals(params.get(0).toString())
                            && "Ljava/lang/String;".equals(params.get(1).toString())
                            && "I".equals(params.get(2).toString())
                            && m.getImplementation() != null) {
                        hasAurogonFilter = true;
                        boolean callsShield = countFcmFilterCalls(m, "shouldShieldFromFreeze") == 1
                            && countFcmFilterCallsWithParamCount(m, "shouldShieldFromFreeze", 2, "Ljava/lang/String;") == 1;
                        boolean hasReasonWrite = false;
                        for (Instruction ins : m.getImplementation().getInstructions()) {
                            if (ins.getOpcode() == Opcode.IPUT && ins instanceof ReferenceInstruction) {
                                Reference ref = ((ReferenceInstruction) ins).getReference();
                                if (ref instanceof FieldReference
                                        && "mContinueReason".equals(((FieldReference) ref).getName())) {
                                    hasReasonWrite = true;
                                    break;
                                }
                            }
                        }
                        if (callsShield && hasReasonWrite) {
                            foundVector9 = true;
                        }
                    }
                }
            }

            // V4: checkApplicationAutoStart (verified against stock IS_INTERNATIONAL_BUILD or shouldAllowC2dmAutoStart)
            boolean foundVector4 = false;
            for (String bqType : new String[] {
                    "Lcom/android/server/am/BroadcastQueueModernStubImpl;",
                    "Lcom/android/server/am/BroadcastQueueImpl;" }) {
                ClassDef bq = patchedMiuiClasses.get(bqType);
                ClassDef stockBq = stockMiuiClasses.get(bqType);
                if (bq == null) continue;
                for (Method m : bq.getMethods()) {
                    if ("checkApplicationAutoStart".equals(m.getName()) && m.getImplementation() != null) {
                        Method stockM = findMatchingMethod(stockBq, m);
                        if (!readsIsInternationalBuild(m)) {
                            if (callsFcmFilter(m, "shouldAllowC2dmAutoStart")) {
                                foundVector4 = true;
                            } else if (stockM != null && replacedIntlReadWithLiteralOne(stockM, m)) {
                                foundVector4 = true;
                            } else if (stockM != null && !readsIsInternationalBuild(stockM)
                                    && containsString(m, "com.google.android.c2dm.intent.RECEIVE")) {
                                foundVector4 = true;
                            }
                        }
                    }
                }
            }

            // V17 removed: ActivityManagerServiceImpl.checkRunningCompatibility must NOT call FcmWakeFilter
            boolean runningCompatUntouched = true;
            ClassDef amsImpl = patchedMiuiClasses.get("Lcom/android/server/am/ActivityManagerServiceImpl;");
            if (amsImpl != null) {
                for (Method m : amsImpl.getMethods()) {
                    if ("checkRunningCompatibility".equals(m.getName()) && callsFcmFilter(m)) {
                        runningCompatUntouched = false;
                    }
                }
            }

            // V14 (miui-services VibRateLimiter site), V18 & V21
            boolean foundVector18 = false;
            boolean hasV14MiuiTarget = false;
            boolean foundV14Miui = false;
            boolean hasFoldPredicate = false;
            boolean foundVector21 = false;
            for (String notifType : new String[] {
                    "Lcom/android/server/notification/NotificationManagerServiceImpl;",
                    "Lcom/android/server/notification/NotificationFilterHelper;" }) {
                ClassDef cd = patchedMiuiClasses.get(notifType);
                if (cd == null) continue;
                for (Method m : cd.getMethods()) {
                    if ("checkFullScreenIntent".equals(m.getName())
                            && !readsIsInternationalBuild(m)
                            && callsFcmFilter(m, "shouldBypassFullScreenIntent")) {
                        foundVector18 = true;
                    }
                    if ("shouldSkipFrequentlyVib".equals(m.getName()) && m.getImplementation() != null) {
                        hasV14MiuiTarget = true;
                        if (callsFcmFilter(m, "shouldBypassAlertRateLimit")) {
                            foundV14Miui = true;
                        }
                    }
                    if (isEligibleUnfoldTarget(m)) {
                        hasFoldPredicate = true;
                    }
                    if (callsFcmFilter(m, "shouldPreventFold")) {
                        foundVector21 = true;
                    }
                }
            }

            // V19: AlarmManagerServiceStubImpl.init (exact IS_INTERNATIONAL_BUILD -> const 1 replacement)
            // + the 4 alarm exemption hooks (isExemptFromSsru, checkAlarmIsAllowedSend, alignAlarmLocked, adjustAlarmLocked)
            boolean hasV19InitTarget = false;
            boolean foundV19Init = false;
            Set<String> v19AlarmTargets = new LinkedHashSet<>();
            Set<String> v19AlarmHooked = new LinkedHashSet<>();
            ClassDef alarmStub = patchedMiuiClasses.get("Lcom/android/server/alarm/AlarmManagerServiceStubImpl;");
            ClassDef stockAlarmStub = stockMiuiClasses.get("Lcom/android/server/alarm/AlarmManagerServiceStubImpl;");
            boolean stockHasAlarmPkgField = hasAlarmPackageField(stockAlarmStub != null ? stockAlarmStub : alarmStub);
            // adjustAlarmLocked also releases an alarm it deferred earlier: the exemption belongs right before isScreenOn()
            boolean v19DeferralOk = true;
            Set<String> v19HookNames = new HashSet<>(Arrays.asList(
                "isExemptFromSsru", "checkAlarmIsAllowedSend", "alignAlarmLocked", "adjustAlarmLocked"));
            if (alarmStub != null) {
                for (Method m : alarmStub.getMethods()) {
                    if ("init".equals(m.getName()) && m.getImplementation() != null) {
                        Method stockInit = findMatchingMethod(stockAlarmStub, m);
                        if (stockInit != null && readsIsInternationalBuild(stockInit)) {
                            hasV19InitTarget = true;
                            if (replacedIntlReadWithLiteralOne(stockInit, m)) {
                                foundV19Init = true;
                            }
                        } else if (stockInit == null && !readsIsInternationalBuild(m)) {
                            foundV19Init = true;
                        }
                    } else if (stockHasAlarmPkgField && v19HookNames.contains(m.getName()) && m.getImplementation() != null) {
                        Method stockAlarmM = findMatchingMethod(stockAlarmStub, m);
                        if (isEligibleAlarmExemptTarget(stockAlarmM != null ? stockAlarmM : m)) {
                            v19AlarmTargets.add(m.getName());
                            if (callsFcmFilter(m, "shouldExemptAlarm")) {
                                v19AlarmHooked.add(m.getName());
                            }
                            if ("adjustAlarmLocked".equals(m.getName())) {
                                List<String> calls = invokedMethodNames(m);
                                int screen = calls.indexOf("isScreenOn");
                                v19DeferralOk = screen < 0
                                    || (screen > 0 && "shouldExemptAlarm".equals(calls.get(screen - 1)));
                            }
                        }
                    }
                }
            }
            boolean foundVector19 = (!hasV19InitTarget || foundV19Init)
                && v19AlarmHooked.containsAll(v19AlarmTargets)
                && v19DeferralOk
                && (foundV19Init || !v19AlarmHooked.isEmpty());

            // V20: ProcessManagerService.isForceStopEnable(ProcessRecord, int)Z
            boolean hasForceStopEnable = false;
            boolean foundVector20 = false;
            ClassDef pms = patchedMiuiClasses.get("Lcom/android/server/am/ProcessManagerService;");
            if (pms != null) {
                for (Method m : pms.getMethods()) {
                    List<? extends CharSequence> params = m.getParameterTypes();
                    if ("isForceStopEnable".equals(m.getName()) && "Z".equals(m.getReturnType())
                            && params.size() == 2
                            && "Lcom/android/server/am/ProcessRecord;".equals(params.get(0).toString())
                            && "I".equals(params.get(1).toString())
                            && m.getImplementation() != null) {
                        hasForceStopEnable = true;
                        if (callsFcmFilter(m, "shouldKeepNotificationsOnClean")) {
                            foundVector20 = true;
                        }
                    }
                }
            }

            // V8 non-regression: PolicyManager.<clinit> must remain byte-for-byte stock (opcode + registers + literals + refs)
            boolean v8Preserved = true;
            if (isHyperos && stockMiuiClasses.containsKey("Lcom/miui/server/greeze/PolicyManager;")) {
                List<String> stockPm = getPolicyManagerClinitSignature(stockMiuiClasses.get("Lcom/miui/server/greeze/PolicyManager;"));
                List<String> patchedPm = getPolicyManagerClinitSignature(patchedMiuiClasses.get("Lcom/miui/server/greeze/PolicyManager;"));
                v8Preserved = !stockPm.isEmpty() && stockPm.equals(patchedPm);
            }

            boolean v14Ok = (!hasV14ServicesTarget || foundV14Services) && (!hasV14MiuiTarget || foundV14Miui);
            boolean reportConsistent = true;
            if (isHyperos && reportJson != null) {
                if (hasNotifAttention && !"pass".equals(extractVectorStatus(reportJson, "v5"))) reportConsistent = false;
                if (hasNotifAttention && !"pass".equals(extractVectorStatus(reportJson, "v7"))) reportConsistent = false;
                if (hasAurogonFilter && !"pass".equals(extractVectorStatus(reportJson, "v9"))) reportConsistent = false;
                if ((hasV14ServicesTarget || hasV14MiuiTarget) && !"pass".equals(extractVectorStatus(reportJson, "v14"))) reportConsistent = false;
                if (hasForceStopEnable && !"pass".equals(extractVectorStatus(reportJson, "v20"))) reportConsistent = false;
                if (hasFoldPredicate && !"pass".equals(extractVectorStatus(reportJson, "v21"))) reportConsistent = false;
            }

            boolean ok = foundVector1 && foundVector2 && foundVector4 && reportConsistent;
            if (isHyperos) {
                ok = ok && foundVector3 && runningCompatUntouched && foundVector18 && foundVector19 && v8Preserved && playSoundLeftStock && v14Ok;
                if (hasNotifAttention) {
                    ok = ok && foundVector5 && foundVector7;
                }
                if (hasAurogonFilter) {
                    ok = ok && foundVector9;
                }
                if (hasIsGmsApp) {
                    ok = ok && foundIsGmsAppStub;
                }
                if (hasForceStopEnable) {
                    ok = ok && foundVector20;
                }
                if (hasFoldPredicate) {
                    ok = ok && foundVector21;
                }
            }

            String summary = "[V1=" + foundVector1 + "(overloads=" + v1HookedOverloads + ")"
                + ", V2=" + foundVector2 + (isHyperos ? "" : "(restrict=" + foundV2MiuiRestrict + ",needAllow=" + foundV2MiuiNeedAllow + ")")
                + ", V3=" + foundVector3 + ", V4=" + foundVector4
                + ", V5=" + foundVector5 + "(grp=" + foundV5Group + "/" + hasV5GroupSite + ",rate=" + foundV5Rate + "/" + hasV5RateSite + ")"
                + ", V7=" + foundVector7 + "(" + v7Mode + ")"
                + ", V8_untouched=" + v8Preserved + ", V9=" + foundVector9
                + ", V14_svc=" + (hasV14ServicesTarget ? String.valueOf(foundV14Services) : "n/a")
                + ", V14_miui=" + (hasV14MiuiTarget ? String.valueOf(foundV14Miui) : "n/a")
                + ", playSoundStock=" + playSoundLeftStock
                + ", V18=" + foundVector18
                + ", V19=" + foundVector19 + "(init=" + foundV19Init + ",alarms=" + v19AlarmHooked.size() + "/" + v19AlarmTargets.size() + ",deferral=" + v19DeferralOk + ")"
                + ", V20=" + foundVector20
                + ", V21=" + foundVector21 + (hasFoldPredicate ? "" : "(n/a)")
                + ", isGmsApp=" + foundIsGmsAppStub
                + ", reportOk=" + reportConsistent + "]";
            System.out.println("  -> Vectors: " + summary);

            if (!runningCompatUntouched) {
                tr.details += "ActivityManagerServiceImpl.checkRunningCompatibility unexpectedly calls FcmWakeFilter. ";
            }
            if (!ok) {
                tr.details += "Semantic invariants missing: " + summary + ". ";
            }
            return ok;

        } catch (Exception e) {
            tr.details += "Semantic verification exception: " + e.getMessage() + ". ";
            return false;
        }
    }

    private static int readU16(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8);
    }

    private static long readU32(byte[] b, int off) {
        return (b[off] & 0xffL)
            | ((b[off + 1] & 0xffL) << 8)
            | ((b[off + 2] & 0xffL) << 16)
            | ((b[off + 3] & 0xffL) << 24);
    }

    private static boolean checkZipDexAlignment(File jarFile) {
        try (RandomAccessFile raf = new RandomAccessFile(jarFile, "r")) {
            long fileLength = raf.length();
            long scanStart = Math.max(0, fileLength - 65558);
            int tailLen = (int) (fileLength - scanStart);
            byte[] tail = new byte[tailLen];
            raf.seek(scanStart);
            raf.readFully(tail);

            int eocdPos = -1;
            for (int i = tailLen - 22; i >= 0; i--) {
                if (tail[i] == 0x50 && tail[i + 1] == 0x4b && tail[i + 2] == 0x05 && tail[i + 3] == 0x06) {
                    eocdPos = i;
                    break;
                }
            }
            if (eocdPos < 0) {
                System.err.println("[!] ZIP EOCD not found in " + jarFile.getName());
                return false;
            }

            long cdSize = readU32(tail, eocdPos + 12);
            long cdOffset = readU32(tail, eocdPos + 16);
            byte[] cd = new byte[(int) cdSize];
            raf.seek(cdOffset);
            raf.readFully(cd);

            int p = 0;
            int dexCount = 0;
            while (p + 46 <= cd.length) {
                if (readU32(cd, p) != 0x02014b50L) break;
                int compressionMethod = readU16(cd, p + 10);
                int nameLen = readU16(cd, p + 28);
                int extraLen = readU16(cd, p + 30);
                int commentLen = readU16(cd, p + 32);
                long lfhOffset = readU32(cd, p + 42);
                String fileName = new String(cd, p + 46, nameLen, StandardCharsets.UTF_8);

                if (fileName.endsWith(".dex")) {
                    dexCount++;
                    if (compressionMethod != 0) {
                        System.err.println("[!] DEX file not STORED (uncompressed): " + fileName);
                        return false;
                    }
                    raf.seek(lfhOffset + 26);
                    int lfhNameLen = Short.reverseBytes(raf.readShort()) & 0xffff;
                    int lfhExtraLen = Short.reverseBytes(raf.readShort()) & 0xffff;
                    long dataOffset = lfhOffset + 30 + lfhNameLen + lfhExtraLen;
                    if (dataOffset % 4 != 0) {
                        System.err.println("[!] DEX file not 4-byte aligned: " + fileName + " at offset " + dataOffset);
                        return false;
                    }
                }
                p += 46 + nameLen + extraLen + commentLen;
            }
            return dexCount > 0;
        } catch (Exception e) {
            System.err.println("[!] Error checking DEX alignment: " + e.getMessage());
            return false;
        }
    }
}
