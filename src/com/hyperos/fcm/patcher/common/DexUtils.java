package com.hyperos.fcm.patcher.common;

import com.android.tools.smali.dexlib2.AccessFlags;
import com.android.tools.smali.dexlib2.DexFileFactory;
import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.builder.BuilderInstruction;
import com.android.tools.smali.dexlib2.builder.BuilderOffsetInstruction;
import com.android.tools.smali.dexlib2.builder.BuilderSwitchPayload;
import com.android.tools.smali.dexlib2.builder.BuilderTryBlock;
import com.android.tools.smali.dexlib2.builder.Label;
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11n;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11x;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21c;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21s;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21t;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction22c;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction22x;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction35c;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderSwitchElement;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.DexFile;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MethodParameter;
import com.android.tools.smali.dexlib2.iface.MultiDexContainer;
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.ThreeRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.reference.FieldReference;
import com.android.tools.smali.dexlib2.iface.reference.MethodReference;
import com.android.tools.smali.dexlib2.iface.reference.StringReference;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference;
import com.android.tools.smali.dexlib2.writer.pool.DexPool;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Common DEX scanning and inspection utilities.
 */
public class DexUtils {

    /**
     * Highest API level supported cleanly by smali-dexlib2 3.0.9 DexWriter (DEX v040).
     * API 35 emits a malformed 112-byte DEX v041 header without container_size/header_offset,
     * and API 36+ throws IllegalArgumentException in VersionMap.mapApiToDexVersion().
     * No new Dalvik opcodes were added between API 34 and API 36+.
     */
    public static final int MAX_SAFE_DEX_API = 34;

    /**
     * Discovers a base class and all of its associated inner, anonymous, and synthetic classes
     * (e.g. FcmWakeFilter, FcmWakeFilter$1, FcmWakeFilter$Inner).
     * Prevents NoClassDefFoundError at runtime when member classes are referenced.
     */
    public static List<ClassDef> findClassesByPrefix(File patcherJar, String baseType) {
        List<ClassDef> results = new ArrayList<>();
        Set<String> seenTypes = new HashSet<>();
        String normalizedBaseType = baseType.endsWith(";") ? baseType : (baseType + ";");
        String prefix = normalizedBaseType.substring(0, normalizedBaseType.length() - 1);

        if (patcherJar != null && patcherJar.exists()) {
            try {
                MultiDexContainer<? extends DexBackedDexFile> container =
                    DexFileFactory.loadDexContainer(patcherJar, null);
                for (String entry : container.getDexEntryNames()) {
                    DexBackedDexFile df = container.getEntry(entry).getDexFile();
                    for (ClassDef cd : df.getClasses()) {
                        String t = cd.getType();
                        if ((t.equals(normalizedBaseType) || t.startsWith(prefix + "$")) && seenTypes.add(t)) {
                            results.add(cd);
                        }
                    }
                }
            } catch (Exception e) {
                System.err.println("Warning: Could not read classes from patcherJar: " + e.getMessage());
            }
        }

        if (results.isEmpty()) {
            String cp = System.getProperty("java.class.path");
            if (cp != null) {
                for (String path : cp.split(File.pathSeparator)) {
                    File f = new File(path);
                    if (f.exists() && (f.getName().endsWith(".jar") || f.getName().endsWith(".dex") || f.getName().endsWith(".apk"))) {
                        try {
                            MultiDexContainer<? extends DexBackedDexFile> container =
                                DexFileFactory.loadDexContainer(f, null);
                            for (String entry : container.getDexEntryNames()) {
                                DexBackedDexFile df = container.getEntry(entry).getDexFile();
                                for (ClassDef cd : df.getClasses()) {
                                    String t = cd.getType();
                                    if ((t.equals(normalizedBaseType) || t.startsWith(prefix + "$")) && seenTypes.add(t)) {
                                        results.add(cd);
                                    }
                                }
                            }
                        } catch (Exception ignored) {}
                    }
                }
            }
        }
        return results;
    }

    public static ClassDef findClassInJarOrClasspath(File patcherJar, String targetType) {
        String normalizedTarget = targetType.endsWith(";") ? targetType : (targetType + ";");
        List<ClassDef> list = findClassesByPrefix(patcherJar, normalizedTarget);
        for (ClassDef cd : list) {
            if (cd.getType().equals(normalizedTarget)) {
                return cd;
            }
        }
        return null;
    }

    /**
     * Checks whether any root DEX entry in {@code jarFile} defines {@code classType}.
     * Streams one DEX entry at a time via ZipFile to avoid retaining the entire multi-DEX
     * container in memory (critical under dalvikvm -Xmx512m on 50MB+ framework JARs).
     */
    public static boolean containerHasClass(File jarFile, String classType) {
        if (jarFile == null || !jarFile.exists() || classType == null || classType.isEmpty()) {
            return false;
        }
        Set<String> found = findPresentClasses(jarFile, Collections.singleton(classType));
        return found.contains(classType);
    }

    /**
     * Scans {@code jarFile} streaming one DEX entry at a time and returns the subset of
     * {@code targetClassTypes} found in any DEX entry. Exits early once all targets are found.
     */
    public static Set<String> findPresentClasses(File jarFile, Collection<String> targetClassTypes) {
        Set<String> found = new HashSet<>();
        if (jarFile == null || !jarFile.exists() || targetClassTypes == null || targetClassTypes.isEmpty()) {
            return found;
        }
        Set<String> wanted = new HashSet<>(targetClassTypes);
        try (ZipFile zip = new ZipFile(jarFile)) {
            byte[] buf = new byte[65536];
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements() && found.size() < wanted.size()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!name.endsWith(".dex") || name.contains("/")) {
                    continue;
                }
                try (InputStream is = zip.getInputStream(entry)) {
                    int initCap = (entry.getSize() > 0 && entry.getSize() <= Integer.MAX_VALUE)
                        ? (int) entry.getSize() : 65536;
                    ByteArrayOutputStream baos = new ByteArrayOutputStream(initCap);
                    int n;
                    while ((n = is.read(buf)) != -1) {
                        baos.write(buf, 0, n);
                    }
                    DexBackedDexFile df = new DexBackedDexFile(null, baos.toByteArray());
                    for (ClassDef cd : df.getClasses()) {
                        String t = cd.getType();
                        if (wanted.contains(t)) {
                            found.add(t);
                            if (found.size() == wanted.size()) {
                                return found;
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            }
            return found;
        } catch (Exception zipErr) {
            // Fallback for raw .dex files or non-standard multi-DEX containers
            try {
                MultiDexContainer<? extends DexBackedDexFile> container =
                    DexFileFactory.loadDexContainer(jarFile, null);
                for (String entry : container.getDexEntryNames()) {
                    MultiDexContainer.DexEntry<? extends DexBackedDexFile> de = container.getEntry(entry);
                    if (de == null) continue;
                    for (ClassDef cd : de.getDexFile().getClasses()) {
                        String t = cd.getType();
                        if (wanted.contains(t)) {
                            found.add(t);
                            if (found.size() == wanted.size()) {
                                return found;
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return found;
    }

    public static int paramRegCount(Method m) {
        int count = AccessFlags.STATIC.isSet(m.getAccessFlags()) ? 0 : 1; // p0 exists only for instance methods
        for (CharSequence pt : m.getParameterTypes()) {
            String s = pt.toString();
            count += (s.equals("J") || s.equals("D")) ? 2 : 1;
        }
        return count;
    }

    /**
     * Resolves the register holding a declared parameter.
     *
     * <p>Parameters occupy the tail of the register frame: {@code this} first for instance
     * methods, then the declared parameters in order, with {@code long} and {@code double}
     * taking two registers each. Computing an offset by hand (for example
     * {@code registerCount - 4} for the first of four parameters) is only correct while every
     * parameter is single-width; one wide parameter shifts every register after it, and the
     * resulting instruction reads a value of the wrong type. That passes the register-bounds
     * check in {@link LinkageVerifier} - the index is still in range - and only surfaces as a
     * verification failure when ART loads the class.
     *
     * @param m          method the parameter is declared on
     * @param totalRegs  register count of the code item being edited
     * @param paramIndex zero-based index over declared parameters, excluding {@code this}
     * @return register holding that parameter, or -1 if the index or register frame is invalid
     */
    public static int paramRegister(Method m, int totalRegs, int paramIndex) {
        if (m == null || paramIndex < 0) {
            return -1;
        }
        int pCount = paramRegCount(m);
        if (totalRegs < pCount) {
            return -1;
        }
        int reg = totalRegs - pCount;
        if (!AccessFlags.STATIC.isSet(m.getAccessFlags())) {
            reg += 1; // step over p0 (this)
        }
        int i = 0;
        for (CharSequence pt : m.getParameterTypes()) {
            String s = pt.toString();
            int width = (s.equals("J") || s.equals("D")) ? 2 : 1;
            if (i == paramIndex) {
                return (reg >= 0 && reg + width <= totalRegs) ? reg : -1;
            }
            reg += width;
            i++;
        }
        return -1;
    }

    /**
     * Index of the last declared parameter, or -1 when the method takes none.
     */
    public static int lastParamIndex(Method m) {
        return m.getParameterTypes().size() - 1;
    }

    /**
     * Whether the declared parameter at {@code paramIndex} has exactly the given type.
     * Used to confirm a vector's assumption about a signature before injecting against it,
     * so an unexpected signature on a newer ROM skips the vector instead of producing a
     * method that fails verification at load time.
     */
    public static boolean paramTypeIs(Method m, int paramIndex, String type) {
        List<? extends CharSequence> params = m.getParameterTypes();
        if (paramIndex < 0 || paramIndex >= params.size()) {
            return false;
        }
        return params.get(paramIndex).toString().equals(type);
    }

    /**
     * Resolves the real callingUid int parameter index of broadcastIntentLocked / broadcastIntentLockedTraced.
     * Checks debug parameter name ("callingUid") first, then falls back to AOSP's invariant
     * (Z ordered, Z sticky, I callingPid, I callingUid) tuple after intentParamIdx.
     */
    public static int findCallingUidParamIndex(Method m, int intentParamIdx) {
        if (m == null) return -1;
        List<? extends MethodParameter> params = m.getParameters();
        int start = Math.max(0, intentParamIdx + 1);
        for (int i = start; i < params.size(); i++) {
            MethodParameter p = params.get(i);
            if ("I".equals(p.getType()) && "callingUid".equals(p.getName())) {
                return i;
            }
        }
        for (int i = start; i + 3 < params.size(); i++) {
            if ("Z".equals(params.get(i).getType())
                    && "Z".equals(params.get(i + 1).getType())
                    && "I".equals(params.get(i + 2).getType())
                    && "I".equals(params.get(i + 3).getType())) {
                return i + 3;
            }
        }
        return -1;
    }

    public static final int MAX_SAFE_METHOD_COUNT = 64000;

    /**
     * Selects the most optimal carrier DEX entry for injecting auxiliary classes (e.g. FcmWakeFilter).
     * Prevents 16-bit method/type reference table overflow (64K limit).
     *
     * 1. Evaluates all existing DEX entries and identifies the one with the maximum headroom (lowest method count).
     * 2. If the best entry has <= MAX_SAFE_METHOD_COUNT (64,000), it is selected as the carrier.
     * 3. If all existing DEX entries are near capacity (> 64,000), allocates a new DEX entry name
     *    (e.g., classes2.dex or classes3.dex).
     */
    public static String selectCarrierDexEntry(MultiDexContainer<? extends DexBackedDexFile> container) {
        List<String> entryNames;
        try {
            entryNames = container.getDexEntryNames();
        } catch (Exception e) {
            return "classes.dex";
        }
        if (entryNames == null || entryNames.isEmpty()) {
            return "classes.dex";
        }

        String bestEntry = null;
        int minMaxTable = Integer.MAX_VALUE;
        int maxDexIndex = 1;

        for (String entryName : entryNames) {
            if (!entryName.endsWith(".dex") || entryName.contains("/")) continue;

            int dexIndex = parseDexIndex(entryName);
            if (dexIndex > maxDexIndex) {
                maxDexIndex = dexIndex;
            }

            try {
                MultiDexContainer.DexEntry<? extends DexBackedDexFile> entry = container.getEntry(entryName);
                if (entry != null) {
                    DexBackedDexFile df = entry.getDexFile();
                    int methodCount = df.getMethodSection().size();
                    int fieldCount = df.getFieldSection().size();
                    int typeCount = df.getTypeSection().size();
                    int protoCount = df.getProtoSection().size();
                    int maxTable = Math.max(Math.max(methodCount, fieldCount), Math.max(typeCount, protoCount));
                    if (maxTable < minMaxTable) {
                        minMaxTable = maxTable;
                        bestEntry = entryName;
                    }
                }
            } catch (Exception ignored) {}
        }

        if (bestEntry != null && minMaxTable <= MAX_SAFE_METHOD_COUNT) {
            return bestEntry;
        }

        int nextIndex = maxDexIndex + 1;
        return nextIndex == 1 ? "classes.dex" : ("classes" + nextIndex + ".dex");
    }

    public static boolean isFcmWakeFilterType(String type) {
        return type != null && (type.equals("Lcom/android/server/am/FcmWakeFilter;")
            || type.startsWith("Lcom/android/server/am/FcmWakeFilter$"));
    }

    /**
     * Clamps Opcodes to a DEX version cleanly writable by dexlib2 3.0.9 (max API 34 / DEX v040).
     * Prevents malformed 112-byte DEX v041 headers (API 35) and VersionMap crashes (API 36+),
     * while replacing null/invalid opcodes with Opcodes.forApi(34) instead of legacy API 20.
     */
    public static Opcodes clampSafeOpcodes(Opcodes opcodes) {
        if (opcodes == null || opcodes.api <= 0 || opcodes.api > MAX_SAFE_DEX_API) {
            return Opcodes.forApi(MAX_SAFE_DEX_API);
        }
        return opcodes;
    }

    public static Opcodes resolveOpcodes(DexBackedDexFile df, Opcodes fallback) {
        Opcodes dfOp = (df != null) ? df.getOpcodes() : null;
        if (dfOp == null && fallback == null) {
            return Opcodes.forApi(MAX_SAFE_DEX_API);
        }
        if (dfOp == null) {
            return clampSafeOpcodes(fallback);
        }
        Opcodes safeDf = clampSafeOpcodes(dfOp);
        if (fallback != null) {
            Opcodes safeFallback = clampSafeOpcodes(fallback);
            if (safeFallback.api > safeDf.api) {
                return safeFallback;
            }
        }
        return safeDf;
    }

    public static String nextOverflowDexName(Collection<String> entryNames, Collection<String> replacementNames) {
        int maxDexIndex = 1;
        if (entryNames != null) {
            for (String existing : entryNames) {
                maxDexIndex = Math.max(maxDexIndex, parseDexIndex(existing));
            }
        }
        if (replacementNames != null) {
            for (String existing : replacementNames) {
                maxDexIndex = Math.max(maxDexIndex, parseDexIndex(existing));
            }
        }
        return "classes" + (maxDexIndex + 1) + ".dex";
    }

    public static int parseDexIndex(String entryName) {
        if (entryName == null) return 1;
        if (entryName.equals("classes.dex")) return 1;
        if (entryName.startsWith("classes") && entryName.endsWith(".dex")) {
            try {
                return Integer.parseInt(entryName.substring(7, entryName.length() - 4));
            } catch (NumberFormatException ignored) {}
        }
        return 1;
    }

    /** True when checkApplicationAutoStart still special-cases C2DM but no longer reads IS_INTERNATIONAL_BUILD. */
    public static boolean hasC2dmAutoStartBypass(MutableMethodImplementation mut) {
        boolean c2dm = false;
        for (BuilderInstruction ins : mut.getInstructions()) {
            if (!(ins instanceof ReferenceInstruction)) continue;
            Object ref = ((ReferenceInstruction) ins).getReference();
            if (ref instanceof FieldReference && ((FieldReference) ref).getName().equals("IS_INTERNATIONAL_BUILD")) {
                return false;
            }
            if (ref instanceof StringReference
                    && "com.google.android.c2dm.intent.RECEIVE".equals(((StringReference) ref).getString())) {
                c2dm = true;
            }
        }
        return c2dm;
    }

    /**
     * Conservative check for whether inserting or replacing instructions at {@code insIdx}
     * falls inside (or on the inclusive end boundary of) any try block.
     * Note: in dexlib2, {@code addInstruction(endIdx, ...)} places new instructions INSIDE a try
     * block whose end label is attached to {@code endIdx}, so {@code insIdx <= end} is checked.
     */
    public static boolean isInsideTryBlock(MutableMethodImplementation mut, int insIdx) {
        if (mut == null || mut.getTryBlocks() == null) return false;
        for (BuilderTryBlock tb : mut.getTryBlocks()) {
            int start = tb.start.getLocation().getIndex();
            int end = tb.end.getLocation().getIndex();
            if (insIdx >= start && insIdx <= end) {
                return true;
            }
        }
        return false;
    }

    /**
     * Conservative forward CFG liveness check: returns true only when every reachable path
     * (including enclosing/boundary try/catch handlers) from startIdx overwrites or exits without reading reg.
     */
    public static boolean isRegisterDeadAt(MutableMethodImplementation mut, int startIdx, int reg) {
        List<BuilderInstruction> insns = mut.getInstructions();
        List<BuilderTryBlock> tryBlocks = mut.getTryBlocks();
        int n = insns.size();
        if (startIdx < 0 || startIdx >= n) return false;

        BitSet visited = new BitSet(n);
        Deque<Integer> work = new ArrayDeque<>();
        work.add(startIdx);
        // Injected throwing instructions inserted at startIdx are included in any try block
        // whose [start, end] covers startIdx (including startIdx == end in dexlib2).
        if (tryBlocks != null) {
            for (BuilderTryBlock tb : tryBlocks) {
                int sIdx = tb.start.getLocation().getIndex();
                int eIdx = tb.end.getLocation().getIndex();
                if (startIdx >= sIdx && startIdx <= eIdx) {
                    work.add(tb.exceptionHandler.getHandler().getLocation().getIndex());
                }
            }
        }

        while (!work.isEmpty()) {
            int pc = work.poll();
            if (pc < 0 || pc >= n || visited.get(pc)) continue;
            visited.set(pc);

            BuilderInstruction ins = insns.get(pc);
            Opcode op = ins.getOpcode();

            if (ins instanceof FiveRegisterInstruction) {
                FiveRegisterInstruction fri = (FiveRegisterInstruction) ins;
                int rc = fri.getRegisterCount();
                if ((rc > 0 && fri.getRegisterC() == reg)
                        || (rc > 1 && fri.getRegisterD() == reg)
                        || (rc > 2 && fri.getRegisterE() == reg)
                        || (rc > 3 && fri.getRegisterF() == reg)
                        || (rc > 4 && fri.getRegisterG() == reg)) {
                    return false;
                }
            }
            if (ins instanceof RegisterRangeInstruction) {
                RegisterRangeInstruction rri = (RegisterRangeInstruction) ins;
                int start = rri.getStartRegister();
                if (rri.getRegisterCount() > 0 && reg >= start && reg < start + rri.getRegisterCount()) {
                    return false;
                }
            }
            if (ins instanceof ThreeRegisterInstruction) {
                int rC = ((ThreeRegisterInstruction) ins).getRegisterC();
                if (rC == reg || (isWideOpReg(op, 2) && rC + 1 == reg)) return false;
            }
            if (ins instanceof TwoRegisterInstruction) {
                int rB = ((TwoRegisterInstruction) ins).getRegisterB();
                if (rB == reg || (isWideOpReg(op, 1) && rB + 1 == reg)) return false;
            }
            if (ins instanceof OneRegisterInstruction) {
                int rA = ((OneRegisterInstruction) ins).getRegisterA();
                // CHECK_CAST has setsRegister()==true in dexlib2 for verifier type narrowing,
                // yet it ALWAYS reads rA and never overwrites it with an independent value.
                boolean readsA = !op.setsRegister() || op.name().endsWith("_2ADDR") || op == Opcode.CHECK_CAST;
                if (readsA && (rA == reg || (op.setsWideRegister() && rA + 1 == reg) || (isWideOpReg(op, 0) && rA + 1 == reg))) {
                    return false;
                }
            }

            // FILL_ARRAY_DATA has canThrow()==false in dexlib2, yet throws NullPointerException on null array.
            if ((op.canThrow() || op == Opcode.FILL_ARRAY_DATA) && tryBlocks != null) {
                for (BuilderTryBlock tb : tryBlocks) {
                    int sIdx = tb.start.getLocation().getIndex();
                    int eIdx = tb.end.getLocation().getIndex();
                    if (pc >= sIdx && pc < eIdx) {
                        work.add(tb.exceptionHandler.getHandler().getLocation().getIndex());
                    }
                }
            }

            if (ins instanceof OneRegisterInstruction && op.setsRegister()
                    && !op.name().endsWith("_2ADDR") && op != Opcode.CHECK_CAST) {
                int rA = ((OneRegisterInstruction) ins).getRegisterA();
                if (rA == reg || (op.setsWideRegister() && rA + 1 == reg)) {
                    continue;
                }
            }

            if (ins instanceof BuilderOffsetInstruction) {
                if (op == Opcode.FILL_ARRAY_DATA) {
                    // Target is an ArrayPayload data block, not executable control flow.
                    if (op.canContinue()) work.add(pc + 1);
                } else {
                    int targetIdx = ((BuilderOffsetInstruction) ins).getTarget().getLocation().getIndex();
                    if (op == Opcode.PACKED_SWITCH || op == Opcode.SPARSE_SWITCH) {
                        if (targetIdx < 0 || targetIdx >= n || !(insns.get(targetIdx) instanceof BuilderSwitchPayload)) {
                            return false;
                        }
                        BuilderSwitchPayload payload = (BuilderSwitchPayload) insns.get(targetIdx);
                        for (BuilderSwitchElement el : payload.getSwitchElements()) {
                            work.add(el.getTarget().getLocation().getIndex());
                        }
                        if (op.canContinue()) work.add(pc + 1);
                    } else {
                        work.add(targetIdx);
                        if (op.canContinue()) work.add(pc + 1);
                    }
                }
            } else if (op.canContinue()) {
                work.add(pc + 1);
            }
        }
        return true;
    }

    /**
     * Exact backward-CFG check proving that register {@code reg} is NEVER overwritten on ANY
     * execution path reaching instruction {@code siteIdx} (covering straight-line prefixes,
     * branches, switches, exception handlers, and backward loops), while safely permitting D8/R8
     * register reuse strictly AFTER {@code siteIdx} on paths that cannot loop back to {@code siteIdx}.
     */
    public static boolean isRegisterUnmodifiedBefore(MutableMethodImplementation mut, int reg, int siteIdx) {
        if (mut == null || reg < 0) return false;
        List<BuilderInstruction> insns = mut.getInstructions();
        int n = insns.size();
        if (siteIdx < 0 || siteIdx >= n) return false;

        List<List<Integer>> preds = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            preds.add(new ArrayList<Integer>());
        }

        List<BuilderTryBlock> tryBlocks = mut.getTryBlocks();
        for (int pc = 0; pc < n; pc++) {
            BuilderInstruction ins = insns.get(pc);
            Opcode op = ins.getOpcode();

            if (ins instanceof BuilderOffsetInstruction) {
                if (op == Opcode.FILL_ARRAY_DATA) {
                    if (op.canContinue() && pc + 1 < n) {
                        preds.get(pc + 1).add(pc);
                    }
                } else {
                    int targetIdx = ((BuilderOffsetInstruction) ins).getTarget().getLocation().getIndex();
                    if (op == Opcode.PACKED_SWITCH || op == Opcode.SPARSE_SWITCH) {
                        if (targetIdx < 0 || targetIdx >= n || !(insns.get(targetIdx) instanceof BuilderSwitchPayload)) {
                            return false;
                        }
                        BuilderSwitchPayload payload = (BuilderSwitchPayload) insns.get(targetIdx);
                        for (BuilderSwitchElement el : payload.getSwitchElements()) {
                            int t = el.getTarget().getLocation().getIndex();
                            if (t >= 0 && t < n) {
                                preds.get(t).add(pc);
                            }
                        }
                        if (op.canContinue() && pc + 1 < n) {
                            preds.get(pc + 1).add(pc);
                        }
                    } else {
                        if (targetIdx >= 0 && targetIdx < n) {
                            preds.get(targetIdx).add(pc);
                        }
                        if (op.canContinue() && pc + 1 < n) {
                            preds.get(pc + 1).add(pc);
                        }
                    }
                }
            } else if (op.canContinue() && pc + 1 < n) {
                preds.get(pc + 1).add(pc);
            }

            if ((op.canThrow() || op == Opcode.FILL_ARRAY_DATA) && tryBlocks != null) {
                for (BuilderTryBlock tb : tryBlocks) {
                    int sIdx = tb.start.getLocation().getIndex();
                    int eIdx = tb.end.getLocation().getIndex();
                    if (pc >= sIdx && pc < eIdx) {
                        int hIdx = tb.exceptionHandler.getHandler().getLocation().getIndex();
                        if (hIdx >= 0 && hIdx < n) {
                            preds.get(hIdx).add(pc);
                        }
                    }
                }
            }
        }

        BitSet visited = new BitSet(n);
        Deque<Integer> work = new ArrayDeque<>();
        for (int p : preds.get(siteIdx)) {
            if (!visited.get(p)) {
                visited.set(p);
                work.add(p);
            }
        }

        while (!work.isEmpty()) {
            int pc = work.poll();
            BuilderInstruction ins = insns.get(pc);
            Opcode op = ins.getOpcode();
            if (ins instanceof OneRegisterInstruction && op.setsRegister() && op != Opcode.CHECK_CAST) {
                int rA = ((OneRegisterInstruction) ins).getRegisterA();
                if (rA == reg || (op.setsWideRegister() && rA + 1 == reg)) {
                    return false;
                }
            }
            for (int p : preds.get(pc)) {
                if (!visited.get(p)) {
                    visited.set(p);
                    work.add(p);
                }
            }
        }
        return true;
    }

    public static boolean isWideOpReg(Opcode op, int operandPos) {
        String name = op.name();
        if (operandPos == 0) {
            if (name.equals("CMP_LONG") || name.equals("CMPL_DOUBLE") || name.equals("CMPG_DOUBLE")) {
                return false;
            }
            return name.contains("_WIDE") || name.endsWith("_LONG") || name.endsWith("_DOUBLE")
                || name.endsWith("_LONG_2ADDR") || name.endsWith("_DOUBLE_2ADDR");
        }
        if (operandPos == 1) {
            if (name.startsWith("SHL_LONG_2ADDR") || name.startsWith("SHR_LONG_2ADDR") || name.startsWith("USHR_LONG_2ADDR")
                    || name.startsWith("INT_TO_") || name.startsWith("FLOAT_TO_")) {
                return false;
            }
            return name.startsWith("MOVE_WIDE") || name.startsWith("LONG_TO_") || name.startsWith("DOUBLE_TO_")
                || name.equals("CMP_LONG") || name.equals("CMPL_DOUBLE") || name.equals("CMPG_DOUBLE")
                || name.endsWith("_LONG") || name.endsWith("_DOUBLE")
                || name.endsWith("_LONG_2ADDR") || name.endsWith("_DOUBLE_2ADDR");
        }
        // operandPos == 2 (rC)
        if (name.startsWith("SHL_LONG") || name.startsWith("SHR_LONG") || name.startsWith("USHR_LONG")) {
            return false;
        }
        return name.equals("CMP_LONG") || name.equals("CMPL_DOUBLE") || name.equals("CMPG_DOUBLE")
            || name.endsWith("_LONG") || name.endsWith("_DOUBLE");
    }

    /**
     * Patches BroadcastQueueModernStubImpl / BroadcastQueueImpl.checkApplicationAutoStart(...) (Vector 4).
     * Preferred path: prepends FcmWakeFilter.shouldAllowC2dmAutoStart(action, pkg) so BOTH
     * c2dm.intent.RECEIVE and c2dm.intent.REGISTRATION bypass AutoStart while honoring MODE
     * (ALL / WHITELIST / BLACKLIST), and neutralizes all stock IS_INTERNATIONAL_BUILD reads to 0
     * so blocked apps do not leak through stock RECEIVE-only branches.
     * Fallback path: replaces all IS_INTERNATIONAL_BUILD reads with const 1 when field/register layout differs.
     *
     * @return patched Method if modified, or {@code m} if already patched/bypassed by ROM, or {@code null} on failure.
     */
    public static Method patchCheckApplicationAutoStart(Method m, String classLabel, String[] noteOut) {
        if (m == null || m.getImplementation() == null) return null;
        MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());

        List<Integer> intlIndices = new ArrayList<>();
        List<Integer> intlRegs = new ArrayList<>();
        boolean alreadyHooked = false;
        FieldReference intentField = null;
        FieldReference actInfoField = null;
        FieldReference appInfoField = null;
        FieldReference pkgNameField = null;

        List<BuilderInstruction> insns = mut.getInstructions();
        if (insns.isEmpty()) return null;

        for (int i = 0; i < insns.size(); i++) {
            BuilderInstruction ins = insns.get(i);
            if (!(ins instanceof ReferenceInstruction)) continue;
            Object ref = ((ReferenceInstruction) ins).getReference();
            if (ref instanceof MethodReference) {
                MethodReference mr = (MethodReference) ref;
                if ("Lcom/android/server/am/FcmWakeFilter;".equals(mr.getDefiningClass())
                        && "shouldAllowC2dmAutoStart".equals(mr.getName())) {
                    alreadyHooked = true;
                }
                continue;
            }
            if (!(ref instanceof FieldReference)) continue;
            FieldReference fr = (FieldReference) ref;
            String defClass = fr.getDefiningClass();
            if (ins instanceof BuilderInstruction21c && ins.getOpcode() == Opcode.SGET_BOOLEAN
                    && fr.getName().equals("IS_INTERNATIONAL_BUILD") && defClass.contains("Build")) {
                intlIndices.add(i);
                intlRegs.add(((BuilderInstruction21c) ins).getRegisterA());
            } else if (intentField == null && ins.getOpcode() == Opcode.IGET_OBJECT
                    && "Lcom/android/server/am/BroadcastRecord;".equals(defClass)
                    && "intent".equals(fr.getName()) && "Landroid/content/Intent;".equals(fr.getType())) {
                intentField = fr;
            } else if (actInfoField == null && ins.getOpcode() == Opcode.IGET_OBJECT
                    && "Landroid/content/pm/ResolveInfo;".equals(defClass)
                    && "activityInfo".equals(fr.getName()) && "Landroid/content/pm/ActivityInfo;".equals(fr.getType())) {
                actInfoField = fr;
            } else if (appInfoField == null && ins.getOpcode() == Opcode.IGET_OBJECT
                    && ("Landroid/content/pm/ActivityInfo;".equals(defClass)
                        || "Landroid/content/pm/ComponentInfo;".equals(defClass))
                    && "applicationInfo".equals(fr.getName()) && "Landroid/content/pm/ApplicationInfo;".equals(fr.getType())) {
                appInfoField = fr;
            } else if (pkgNameField == null && ins.getOpcode() == Opcode.IGET_OBJECT
                    && ("Landroid/content/pm/ApplicationInfo;".equals(defClass)
                        || "Landroid/content/pm/PackageItemInfo;".equals(defClass))
                    && "packageName".equals(fr.getName()) && "Ljava/lang/String;".equals(fr.getType())) {
                pkgNameField = fr;
            }
        }

        // Idempotency: if FcmWakeFilter.shouldAllowC2dmAutoStart is already injected, never double-prepend.
        if (alreadyHooked) {
            if (!intlIndices.isEmpty()) {
                for (int k = 0; k < intlIndices.size(); k++) {
                    int idx = intlIndices.get(k);
                    int reg = intlRegs.get(k);
                    mut.replaceInstruction(idx, reg < 16
                        ? new BuilderInstruction11n(Opcode.CONST_4, reg, 0)
                        : new BuilderInstruction21s(Opcode.CONST_16, reg, 0));
                }
                if (noteOut != null && noteOut.length > 0) {
                    noteOut[0] = classLabel + ".checkApplicationAutoStart (FcmWakeFilter RECEIVE+REGISTRATION)";
                }
                return new ImmutableMethod(
                    m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                    m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut);
            }
            if (noteOut != null && noteOut.length > 0) {
                noteOut[0] = classLabel + ".checkApplicationAutoStart (FcmWakeFilter RECEIVE+REGISTRATION)";
            }
            System.out.println("    -> [PASS] " + classLabel + ".checkApplicationAutoStart already hooked with FcmWakeFilter.shouldAllowC2dmAutoStart");
            return m;
        }

        int brIdx = -1;
        int riIdx = -1;
        List<? extends CharSequence> params = m.getParameterTypes();
        for (int p = 0; p < params.size(); p++) {
            String pt = params.get(p).toString();
            if (brIdx == -1 && "Lcom/android/server/am/BroadcastRecord;".equals(pt)) {
                brIdx = p;
            } else if (riIdx == -1 && "Landroid/content/pm/ResolveInfo;".equals(pt)) {
                riIdx = p;
            }
        }

        int totalRegs = mut.getRegisterCount();
        int ownLocals = totalRegs - paramRegCount(m);
        int brReg = brIdx >= 0 ? paramRegister(m, totalRegs, brIdx) : -1;
        int riReg = riIdx >= 0 ? paramRegister(m, totalRegs, riIdx) : -1;

        // Prepending at index 0 via MutableMethodImplementation.addInstruction(0, ...) inserts new
        // MethodLocations BEFORE existing location 0, so any TryBlock starting at index 0 stays
        // attached to the original instruction 0 (stockLabel) and never encloses our preamble.
        boolean canInjectFilter = "Z".equals(m.getReturnType())
            && ownLocals >= 3
            && brReg >= 0 && riReg >= 0
            && intentField != null && actInfoField != null && appInfoField != null && pkgNameField != null;

        if (canInjectFilter) {
            for (int k = 0; k < intlIndices.size(); k++) {
                int idx = intlIndices.get(k);
                int reg = intlRegs.get(k);
                // Neutralize every stock IS_INTERNATIONAL_BUILD RECEIVE-only branch to 0 so WHITELIST/BLACKLIST
                // mode is enforced strictly by our FcmWakeFilter.shouldAllowC2dmAutoStart preamble.
                mut.replaceInstruction(idx, reg < 16
                    ? new BuilderInstruction11n(Opcode.CONST_4, reg, 0)
                    : new BuilderInstruction21s(Opcode.CONST_16, reg, 0));
            }

            ImmutableMethodReference getActionRef = new ImmutableMethodReference(
                "Landroid/content/Intent;", "getAction", Collections.emptyList(), "Ljava/lang/String;");
            ImmutableMethodReference allowAutoStartRef = new ImmutableMethodReference(
                "Lcom/android/server/am/FcmWakeFilter;", "shouldAllowC2dmAutoStart",
                Arrays.asList("Ljava/lang/String;", "Ljava/lang/String;"), "Z");

            Label stockLabel = mut.newLabelForIndex(0);
            int cur = 0;
            // v0 = BroadcastRecord -> Intent -> action; v1 = null or packageName (strictly Zero/String merge!)
            // v2 = temporary ResolveInfo -> ActivityInfo -> ApplicationInfo traversal register.
            mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, 0, brReg));
            mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, 0, stockLabel));
            mut.addInstruction(cur++, new BuilderInstruction22c(Opcode.IGET_OBJECT, 0, 0, intentField));
            mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, 0, stockLabel));
            mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 1, 0, 0, 0, 0, 0, getActionRef));
            mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, 0));
            mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, 0, stockLabel));
            mut.addInstruction(cur++, new BuilderInstruction11n(Opcode.CONST_4, 1, 0));
            mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, 2, riReg));

            int callFilterIdx = cur;
            mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 2, 0, 1, 0, 0, 0, allowAutoStartRef));
            mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, 0));
            mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, 0, stockLabel));
            mut.addInstruction(cur++, new BuilderInstruction11n(Opcode.CONST_4, 0, 1));
            mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.RETURN, 0));

            Label callFilterLabel = mut.newLabelForIndex(callFilterIdx);
            int walk = callFilterIdx;
            mut.addInstruction(walk++, new BuilderInstruction21t(Opcode.IF_EQZ, 2, callFilterLabel));
            mut.addInstruction(walk++, new BuilderInstruction22c(Opcode.IGET_OBJECT, 2, 2, actInfoField));
            mut.addInstruction(walk++, new BuilderInstruction21t(Opcode.IF_EQZ, 2, callFilterLabel));
            mut.addInstruction(walk++, new BuilderInstruction22c(Opcode.IGET_OBJECT, 2, 2, appInfoField));
            mut.addInstruction(walk++, new BuilderInstruction21t(Opcode.IF_EQZ, 2, callFilterLabel));
            mut.addInstruction(walk++, new BuilderInstruction22c(Opcode.IGET_OBJECT, 1, 2, pkgNameField));

            if (noteOut != null && noteOut.length > 0) {
                noteOut[0] = classLabel + ".checkApplicationAutoStart (FcmWakeFilter RECEIVE+REGISTRATION)";
            }
            System.out.println("    -> [PASS] Injected FcmWakeFilter.shouldAllowC2dmAutoStart (RECEIVE + REGISTRATION) into "
                + classLabel + ".checkApplicationAutoStart"
                + (!intlIndices.isEmpty() ? " (IS_INTERNATIONAL_BUILD -> 0 x" + intlIndices.size() + ")" : ""));
            return new ImmutableMethod(
                m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut);
        }

        if (!intlIndices.isEmpty()) {
            for (int k = 0; k < intlIndices.size(); k++) {
                int idx = intlIndices.get(k);
                int reg = intlRegs.get(k);
                mut.replaceInstruction(idx, reg < 16
                    ? new BuilderInstruction11n(Opcode.CONST_4, reg, 1)
                    : new BuilderInstruction21s(Opcode.CONST_16, reg, 1));
                System.out.println("    -> Replaced Build.IS_INTERNATIONAL_BUILD with const v" + reg + ", 1 at index " + idx);
            }
            if (noteOut != null && noteOut.length > 0) {
                noteOut[0] = classLabel + ".checkApplicationAutoStart (IS_INTERNATIONAL_BUILD -> const 1)";
            }
            return new ImmutableMethod(
                m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut);
        }

        if (hasC2dmAutoStartBypass(mut)) {
            if (noteOut != null && noteOut.length > 0) {
                noteOut[0] = classLabel + ".checkApplicationAutoStart (NOT hooked; ROM no longer reads IS_INTERNATIONAL_BUILD)";
            }
            System.err.println("    -> [WARNING] " + classLabel + ".checkApplicationAutoStart was NOT hooked (hook targets missing and ROM no longer reads IS_INTERNATIONAL_BUILD)");
            return m;
        }
        return null;
    }

    public static byte[] writeDexBytes(File workDir, String tempName, Collection<ClassDef> classes, final Opcodes opcodes)
            throws IOException {
        final Set<ClassDef> classesSet = new LinkedHashSet<>(classes);
        final Opcodes effectiveOpcodes = clampSafeOpcodes(opcodes);
        DexFile outDexFile = new DexFile() {
            @Override public Set<? extends ClassDef> getClasses() { return classesSet; }
            @Override public Opcodes getOpcodes() { return effectiveOpcodes; }
        };
        File tempDex = new File(workDir, tempName);
        try {
            DexPool.writeTo(tempDex.getAbsolutePath(), outDexFile);
            return Files.readAllBytes(tempDex.toPath());
        } finally {
            if (tempDex.exists()) {
                tempDex.delete();
            }
        }
    }

    private static int readDexLe32(byte[] dex, int off) {
        return (dex[off] & 0xff)
            | ((dex[off + 1] & 0xff) << 8)
            | ((dex[off + 2] & 0xff) << 16)
            | ((dex[off + 3] & 0xff) << 24);
    }

    private static boolean exceedsDex16BitTables(byte[] dex) {
        if (dex == null || dex.length < 96) return false;
        int typeIds = readDexLe32(dex, 64);
        int protoIds = readDexLe32(dex, 72);
        int fieldIds = readDexLe32(dex, 80);
        int methodIds = readDexLe32(dex, 88);
        return typeIds > 65535 || protoIds > 65535 || fieldIds > 65536 || methodIds > 65536;
    }

    private static boolean isUnsignedShortOverflow(Throwable e) {
        StringBuilder errBuf = new StringBuilder();
        Throwable cur = e;
        while (cur != null) {
            errBuf.append(' ').append(cur.toString());
            cur = cur.getCause();
        }
        return errBuf.toString().contains("Unsigned short value out of range");
    }

    /**
     * Partitions {@code classesList} in-place using an in-memory DexPool so that the primary
     * chunk fits strictly inside 16-bit DEX table bounds (<= 65,535), always retaining at least
     * one class (never producing 0-class DEX entries) and moving overflowing unprotected tail
     * classes into {@code spilledClasses}.
     *
     * @return number of classes spilled, or 0 if partitioning cannot resolve the overflow.
     */
    private static int partitionOverflowWithDexPool(List<ClassDef> classesList,
                                                    List<ClassDef> spilledClasses,
                                                    Opcodes effectiveOpcodes,
                                                    Predicate<String> isProtected) {
        if (classesList.size() <= 1) {
            return 0;
        }
        List<ClassDef> protectedList = new ArrayList<>();
        List<ClassDef> unprotectedList = new ArrayList<>();
        for (ClassDef cd : classesList) {
            if (isProtected != null && isProtected.test(cd.getType())) {
                protectedList.add(cd);
            } else {
                unprotectedList.add(cd);
            }
        }
        if (unprotectedList.isEmpty()) {
            return 0;
        }

        DexPool pool = new DexPool(effectiveOpcodes);
        List<ClassDef> kept = new ArrayList<>(classesList.size());

        // 1. Always intern all protected classes first.
        for (ClassDef cd : protectedList) {
            pool.internClass(cd);
            kept.add(cd);
        }
        if (pool.hasOverflowed(65535)) {
            return 0;
        }

        // 2. Guarantee at least one class remains in this DEX so we never emit 0-class DEX loops.
        int uStart = 0;
        if (kept.isEmpty()) {
            ClassDef anchor = unprotectedList.get(0);
            pool.internClass(anchor);
            if (pool.hasOverflowed(65535)) {
                return 0;
            }
            kept.add(anchor);
            uStart = 1;
        }

        // 3. Adaptively pack as many leading unprotected classes as fit (binary step halving),
        //    spilling the overflowing tail so large 300+ class DEXes resolve in O(log N) steps.
        int pos = uStart;
        int totalUnprotected = unprotectedList.size();
        while (pos < totalUnprotected) {
            int remaining = totalUnprotected - pos;
            int step = Math.max(1, remaining / 2);
            boolean placedAny = false;
            while (step >= 1) {
                pool.mark();
                for (int i = 0; i < step; i++) {
                    pool.internClass(unprotectedList.get(pos + i));
                }
                if (!pool.hasOverflowed(65535)) {
                    for (int i = 0; i < step; i++) {
                        kept.add(unprotectedList.get(pos + i));
                    }
                    pos += step;
                    placedAny = true;
                    break;
                }
                pool.reset();
                if (step == 1) {
                    break;
                }
                step /= 2;
            }
            if (!placedAny) {
                // Remaining tail cannot fit into this DEX; spill it to overflow DEXes.
                break;
            }
        }

        int spilledCount = totalUnprotected - pos;
        if (spilledCount <= 0) {
            return 0;
        }

        classesList.clear();
        classesList.addAll(kept);
        for (int i = pos; i < totalUnprotected; i++) {
            spilledClasses.add(unprotectedList.get(i));
        }
        return spilledCount;
    }

    /**
     * Writes a modified DEX entry while automatically spilling unprotected tail classes if any
     * 16-bit DEX reference section (method/field/type/proto/call_site/method_handle) overflows.
     */
    public static byte[] writeDexWithSpill(File workDir,
                                           String tempPrefix,
                                           String entryName,
                                           String carrierEntryName,
                                           List<ClassDef> classesList,
                                           List<ClassDef> spilledClasses,
                                           final Opcodes opcodes,
                                           Predicate<String> isProtected) throws IOException {
        final Opcodes effectiveOpcodes = clampSafeOpcodes(opcodes);
        boolean usedPoolPartition = false;
        int adaptiveAttempts = 0;
        while (true) {
            try {
                byte[] dexBytes = writeDexBytes(workDir, tempPrefix + entryName, classesList, effectiveOpcodes);
                if (exceedsDex16BitTables(dexBytes)) {
                    throw new IOException("Unsigned short value out of range: DEX section exceeds 64K entries");
                }
                return dexBytes;
            } catch (Exception e) {
                if (isUnsignedShortOverflow(e) && classesList.size() > 1) {
                    int spilledCount = 0;
                    if (!usedPoolPartition) {
                        usedPoolPartition = true;
                        System.out.println("  -> [DEX-GUARD] 64K DEX table limit exceeded in " + entryName
                            + ". Partitioning unprotected tail classes toward " + carrierEntryName + "...");
                        spilledCount = partitionOverflowWithDexPool(classesList, spilledClasses, effectiveOpcodes, isProtected);
                    }
                    if (spilledCount == 0 && adaptiveAttempts < 64) {
                        // Fallback adaptive halving: spill half of remaining unprotected classes while
                        // strictly keeping classesList.size() > 1 so 0-class DEXes are impossible.
                        adaptiveAttempts++;
                        int spillable = 0;
                        for (ClassDef c : classesList) {
                            if (isProtected == null || !isProtected.test(c.getType())) {
                                spillable++;
                            }
                        }
                        int maxRemovable = Math.min(spillable, classesList.size() - 1);
                        int targetSpill = maxRemovable > 0 ? Math.max(1, maxRemovable / 2) : 0;
                        if (targetSpill > 0) {
                            System.out.println("  -> [DEX-GUARD] Adaptive spill attempt " + adaptiveAttempts
                                + " in " + entryName + ": moving " + targetSpill + " tail class(es) toward " + carrierEntryName + "...");
                            int idx = classesList.size() - 1;
                            while (idx >= 0 && spilledCount < targetSpill && classesList.size() > 1) {
                                ClassDef candidate = classesList.get(idx);
                                if (isProtected == null || !isProtected.test(candidate.getType())) {
                                    classesList.remove(idx);
                                    spilledClasses.add(candidate);
                                    spilledCount++;
                                }
                                idx--;
                            }
                        }
                    }
                    if (spilledCount == 0) {
                        if (e instanceof IOException) throw (IOException) e;
                        if (e instanceof RuntimeException) throw (RuntimeException) e;
                        throw new IOException("64K table overflow in " + entryName + " with no spillable classes", e);
                    }
                } else {
                    if (e instanceof IOException) throw (IOException) e;
                    if (e instanceof RuntimeException) throw (RuntimeException) e;
                    throw new IOException("Failed to write DEX " + entryName + ": " + e.getMessage(), e);
                }
            }
        }
    }

    /**
     * Safely writes spilled/carrier classes into one or more newly allocated DEX entries
     * (classes(N+1).dex, classes(N+2).dex, ...) so a large multi-DEX spill can never exceed 64K.
     */
    public static void writeOverflowDexes(File workDir,
                                          String tempPrefix,
                                          Collection<String> existingEntryNames,
                                          Map<String, byte[]> replacementDexMap,
                                          List<ClassDef> pendingClasses,
                                          String preferredFirstEntryName,
                                          final Opcodes opcodes,
                                          Predicate<String> isProtected) throws IOException {
        final Opcodes effectiveOpcodes = clampSafeOpcodes(opcodes);
        List<ClassDef> remaining = new ArrayList<>(pendingClasses);
        pendingClasses.clear();
        String nextName = preferredFirstEntryName;
        int maxRounds = Math.max(32, remaining.size() + 1);
        int rounds = 0;
        while (!remaining.isEmpty() && rounds < maxRounds) {
            rounds++;
            String entryName = (nextName != null && !replacementDexMap.containsKey(nextName))
                ? nextName
                : nextOverflowDexName(existingEntryNames, replacementDexMap.keySet());
            nextName = null;
            List<ClassDef> chunk = new ArrayList<>(remaining);
            List<ClassDef> nextSpill = new ArrayList<>();
            byte[] bytes = writeDexWithSpill(
                workDir, tempPrefix, entryName, entryName, chunk, nextSpill, effectiveOpcodes, isProtected);
            if (chunk.isEmpty()) {
                throw new IOException("Overflow DEX synthesis made zero progress for " + entryName
                    + " (" + remaining.size() + " classes remaining)");
            }
            replacementDexMap.put(entryName, bytes);
            System.out.println("  -> [PASS] Synthesized overflow/carrier entry " + entryName
                + " (" + chunk.size() + " classes, " + bytes.length + " bytes)");
            remaining = nextSpill;
        }
        if (!remaining.isEmpty()) {
            throw new IOException("Unable to fit " + remaining.size() + " spilled classes after " + rounds + " overflow DEXs");
        }
    }
}
