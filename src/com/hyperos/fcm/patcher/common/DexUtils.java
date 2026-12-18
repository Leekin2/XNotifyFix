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
import com.android.tools.smali.dexlib2.iface.reference.StringReference;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference;
import com.android.tools.smali.dexlib2.writer.pool.DexPool;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Common DEX scanning and inspection utilities.
 */
public class DexUtils {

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

    public static boolean containerHasClass(File jarFile, String classType) {
        if (jarFile == null || !jarFile.exists()) {
            return false;
        }
        try {
            MultiDexContainer<? extends DexBackedDexFile> container =
                DexFileFactory.loadDexContainer(jarFile, null);
            for (String entry : container.getDexEntryNames()) {
                DexBackedDexFile df = container.getEntry(entry).getDexFile();
                for (ClassDef cd : df.getClasses()) {
                    if (cd.getType().equals(classType)) {
                        return true;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return false;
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
     * @return register holding that parameter, or -1 if the index is out of range
     */
    public static int paramRegister(Method m, int totalRegs, int paramIndex) {
        if (paramIndex < 0) {
            return -1;
        }
        int reg = totalRegs - paramRegCount(m);
        if (!AccessFlags.STATIC.isSet(m.getAccessFlags())) {
            reg += 1; // step over p0 (this)
        }
        int i = 0;
        for (CharSequence pt : m.getParameterTypes()) {
            if (i == paramIndex) {
                return reg >= 0 && reg < totalRegs ? reg : -1;
            }
            String s = pt.toString();
            reg += (s.equals("J") || s.equals("D")) ? 2 : 1;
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
     * 2. If the best entry has <= MAX_SAFE_METHOD_COUNT (65,000), it is selected as the carrier.
     * 3. If all existing DEX entries are near capacity (> 65,000 methods), allocates a new DEX entry name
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
            if (!entryName.endsWith(".dex")) continue;

            int dexIndex = 1;
            if (entryName.equals("classes.dex")) {
                dexIndex = 1;
            } else if (entryName.startsWith("classes") && entryName.endsWith(".dex")) {
                try {
                    String numStr = entryName.substring(7, entryName.length() - 4);
                    dexIndex = Integer.parseInt(numStr);
                } catch (NumberFormatException ignored) {}
            }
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

    public static Opcodes resolveOpcodes(DexBackedDexFile df, Opcodes fallback) {
        if (df != null && df.getOpcodes() != null) {
            return df.getOpcodes();
        }
        return fallback != null ? fallback : Opcodes.getDefault();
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
                boolean readsA = !op.setsRegister() || op.name().endsWith("_2ADDR");
                if (readsA && (rA == reg || (op.setsWideRegister() && rA + 1 == reg) || (isWideOpReg(op, 0) && rA + 1 == reg))) {
                    return false;
                }
            }

            if (op.canThrow() && tryBlocks != null) {
                for (BuilderTryBlock tb : tryBlocks) {
                    int sIdx = tb.start.getLocation().getIndex();
                    int eIdx = tb.end.getLocation().getIndex();
                    if (pc >= sIdx && pc < eIdx) {
                        work.add(tb.exceptionHandler.getHandler().getLocation().getIndex());
                    }
                }
            }

            if (ins instanceof OneRegisterInstruction && op.setsRegister() && !op.name().endsWith("_2ADDR")) {
                int rA = ((OneRegisterInstruction) ins).getRegisterA();
                if (rA == reg || (op.setsWideRegister() && rA + 1 == reg)) {
                    continue;
                }
            }

            if (ins instanceof BuilderOffsetInstruction) {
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
            } else if (op.canContinue()) {
                work.add(pc + 1);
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
     * (ALL / WHITELIST / BLACKLIST), and neutralizes the stock IS_INTERNATIONAL_BUILD read to 0
     * so blocked apps do not leak through the stock RECEIVE-only branch.
     * Fallback path: replaces IS_INTERNATIONAL_BUILD with const 1 when field/register layout differs.
     *
     * @return patched Method if modified, or {@code m} if already bypassed by ROM, or {@code null} on failure.
     */
    public static Method patchCheckApplicationAutoStart(Method m, String classLabel, String[] noteOut) {
        if (m == null || m.getImplementation() == null) return null;
        MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());

        int intlIdx = -1;
        int intlReg = -1;
        FieldReference intentField = null;
        FieldReference actInfoField = null;
        FieldReference appInfoField = null;
        FieldReference pkgNameField = null;

        List<BuilderInstruction> insns = mut.getInstructions();
        for (int i = 0; i < insns.size(); i++) {
            BuilderInstruction ins = insns.get(i);
            if (!(ins instanceof ReferenceInstruction)) continue;
            Object ref = ((ReferenceInstruction) ins).getReference();
            if (!(ref instanceof FieldReference)) continue;
            FieldReference fr = (FieldReference) ref;
            if (intlIdx == -1 && ins instanceof BuilderInstruction21c && ins.getOpcode() == Opcode.SGET_BOOLEAN
                    && fr.getName().equals("IS_INTERNATIONAL_BUILD") && fr.getDefiningClass().contains("Build")) {
                intlIdx = i;
                intlReg = ((BuilderInstruction21c) ins).getRegisterA();
            } else if (intentField == null && ins.getOpcode() == Opcode.IGET_OBJECT
                    && fr.getDefiningClass().equals("Lcom/android/server/am/BroadcastRecord;")
                    && fr.getName().equals("intent") && fr.getType().equals("Landroid/content/Intent;")) {
                intentField = fr;
            } else if (actInfoField == null && ins.getOpcode() == Opcode.IGET_OBJECT
                    && fr.getDefiningClass().equals("Landroid/content/pm/ResolveInfo;")
                    && fr.getName().equals("activityInfo") && fr.getType().equals("Landroid/content/pm/ActivityInfo;")) {
                actInfoField = fr;
            } else if (appInfoField == null && ins.getOpcode() == Opcode.IGET_OBJECT
                    && fr.getDefiningClass().equals("Landroid/content/pm/ActivityInfo;")
                    && fr.getName().equals("applicationInfo") && fr.getType().equals("Landroid/content/pm/ApplicationInfo;")) {
                appInfoField = fr;
            } else if (pkgNameField == null && ins.getOpcode() == Opcode.IGET_OBJECT
                    && fr.getDefiningClass().equals("Landroid/content/pm/ApplicationInfo;")
                    && fr.getName().equals("packageName") && fr.getType().equals("Ljava/lang/String;")) {
                pkgNameField = fr;
            }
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

        boolean canInjectFilter = "Z".equals(m.getReturnType())
            && ownLocals >= 3
            && brReg >= 0 && riReg >= 0
            && intentField != null && actInfoField != null && appInfoField != null && pkgNameField != null
            && !isInsideTryBlock(mut, 0);

        if (canInjectFilter) {
            if (intlIdx != -1) {
                // Neutralize stock IS_INTERNATIONAL_BUILD RECEIVE-only branch to 0 so WHITELIST/BLACKLIST
                // mode is enforced strictly by our FcmWakeFilter.shouldAllowC2dmAutoStart preamble.
                mut.replaceInstruction(intlIdx, intlReg < 16
                    ? new BuilderInstruction11n(Opcode.CONST_4, intlReg, 0)
                    : new BuilderInstruction21s(Opcode.CONST_16, intlReg, 0));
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
                + classLabel + ".checkApplicationAutoStart" + (intlIdx != -1 ? " (IS_INTERNATIONAL_BUILD -> 0)" : ""));
            return new ImmutableMethod(
                m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut);
        }

        if (intlIdx != -1) {
            mut.replaceInstruction(intlIdx, intlReg < 16
                ? new BuilderInstruction11n(Opcode.CONST_4, intlReg, 1)
                : new BuilderInstruction21s(Opcode.CONST_16, intlReg, 1));
            if (noteOut != null && noteOut.length > 0) {
                noteOut[0] = classLabel + ".checkApplicationAutoStart (IS_INTERNATIONAL_BUILD -> const 1)";
            }
            System.out.println("    -> Replaced Build.IS_INTERNATIONAL_BUILD with const v" + intlReg + ", 1 at index " + intlIdx);
            return new ImmutableMethod(
                m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut);
        }

        if (hasC2dmAutoStartBypass(mut)) {
            if (noteOut != null && noteOut.length > 0) {
                noteOut[0] = classLabel + ".checkApplicationAutoStart (already bypassed by ROM)";
            }
            System.out.println("    -> [PASS] C2DM auto-start gate is already open in this ROM (no IS_INTERNATIONAL_BUILD read)");
            return m;
        }
        return null;
    }

    public static byte[] writeDexBytes(File workDir, String tempName, Collection<ClassDef> classes, final Opcodes opcodes)
            throws IOException {
        final Set<ClassDef> classesSet = new LinkedHashSet<>(classes);
        final Opcodes effectiveOpcodes = opcodes != null ? opcodes : Opcodes.getDefault();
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
        return typeIds > 65535 || protoIds > 65535 || fieldIds > 65535 || methodIds > 65535;
    }

    /**
     * Writes a modified DEX entry while automatically spilling unprotected tail classes if any
     * 16-bit DEX reference section (method/field/type/proto) overflows 65,535 entries.
     */
    public static byte[] writeDexWithSpill(File workDir,
                                           String tempPrefix,
                                           String entryName,
                                           String carrierEntryName,
                                           List<ClassDef> classesList,
                                           List<ClassDef> spilledClasses,
                                           final Opcodes opcodes,
                                           Predicate<String> isProtected) throws IOException {
        int spillAttempts = 0;
        while (true) {
            try {
                byte[] dexBytes = writeDexBytes(workDir, tempPrefix + entryName, classesList, opcodes);
                if (exceedsDex16BitTables(dexBytes)) {
                    throw new IOException("Unsigned short value out of range: DEX section exceeds 65535 entries");
                }
                return dexBytes;
            } catch (Exception e) {
                StringBuilder errBuf = new StringBuilder(e.toString());
                Throwable t = e.getCause();
                while (t != null) {
                    errBuf.append(' ').append(t.toString());
                    t = t.getCause();
                }
                if (errBuf.toString().contains("Unsigned short value out of range")
                        && spillAttempts < 10 && classesList.size() > 1) {
                    spillAttempts++;
                    System.out.println("  -> [DEX-GUARD] 64K DEX table limit exceeded in " + entryName
                        + " (attempt " + spillAttempts + "). Spilling tail classes toward " + carrierEntryName + "...");
                    int spilledCount = 0;
                    int idx = classesList.size() - 1;
                    while (idx >= 0 && spilledCount < 30) {
                        ClassDef candidate = classesList.get(idx);
                        if (isProtected == null || !isProtected.test(candidate.getType())) {
                            classesList.remove(idx);
                            spilledClasses.add(candidate);
                            spilledCount++;
                        }
                        idx--;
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
        List<ClassDef> remaining = new ArrayList<>(pendingClasses);
        pendingClasses.clear();
        String nextName = preferredFirstEntryName;
        int rounds = 0;
        while (!remaining.isEmpty() && rounds < 10) {
            rounds++;
            String entryName = (nextName != null && !replacementDexMap.containsKey(nextName))
                ? nextName
                : nextOverflowDexName(existingEntryNames, replacementDexMap.keySet());
            nextName = null;
            List<ClassDef> chunk = new ArrayList<>(remaining);
            List<ClassDef> nextSpill = new ArrayList<>();
            byte[] bytes = writeDexWithSpill(
                workDir, tempPrefix, entryName, entryName, chunk, nextSpill, opcodes, isProtected);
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
