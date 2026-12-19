package com.hyperos.fcm.patcher.common;

import com.android.tools.smali.dexlib2.AccessFlags;
import com.android.tools.smali.dexlib2.DexFileFactory;
import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.ExceptionHandler;
import com.android.tools.smali.dexlib2.iface.Field;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MethodImplementation;
import com.android.tools.smali.dexlib2.iface.MultiDexContainer;
import com.android.tools.smali.dexlib2.iface.TryBlock;
import com.android.tools.smali.dexlib2.iface.instruction.DualReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.Instruction;
import com.android.tools.smali.dexlib2.iface.instruction.OffsetInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.PayloadInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.SwitchElement;
import com.android.tools.smali.dexlib2.iface.instruction.SwitchPayload;
import com.android.tools.smali.dexlib2.iface.instruction.ThreeRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.formats.UnknownInstruction;
import com.android.tools.smali.dexlib2.iface.reference.CallSiteReference;
import com.android.tools.smali.dexlib2.iface.reference.FieldReference;
import com.android.tools.smali.dexlib2.iface.reference.MethodHandleReference;
import com.android.tools.smali.dexlib2.iface.reference.MethodProtoReference;
import com.android.tools.smali.dexlib2.iface.reference.MethodReference;
import com.android.tools.smali.dexlib2.iface.reference.Reference;
import com.android.tools.smali.dexlib2.iface.reference.TypeReference;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Validates structural integrity, register safety, control-flow/try-block bounds, and
 * referential linkage across repacked Multi-DEX archives.
 *
 * Streams one DEX entry at a time from ZipFile to stay safely within dalvikvm -Xmx512m
 * on 50MB+ framework JARs.
 */
public class LinkageVerifier {

    private static final int MAX_VIOLATIONS = 200;

    // Standard instance methods declared on java.lang.Object (always inherited by every class).
    private static final Set<String> OBJECT_INSTANCE_METHODS = new HashSet<>(Arrays.asList(
        "getClass()Ljava/lang/Class;",
        "hashCode()I",
        "equals(Ljava/lang/Object;)Z",
        "clone()Ljava/lang/Object;",
        "toString()Ljava/lang/String;",
        "notify()V",
        "notifyAll()V",
        "wait()V",
        "wait(J)V",
        "wait(JI)V",
        "finalize()V"
    ));

    private static final class ViolationCollector {
        final List<String> items = new ArrayList<>();
        int totalCount = 0;

        void add(String msg) {
            totalCount++;
            if (items.size() < MAX_VIOLATIONS) {
                items.add(msg);
            }
        }

        boolean isEmpty() {
            return totalCount == 0;
        }
    }

    private interface DexVisitor {
        void visit(String entryName, DexBackedDexFile df);
    }

    public static boolean verifyJarLinkage(File jarFile, String targetPrefix) {
        return verifyJarLinkage(jarFile, targetPrefix, null);
    }

    /**
     * Same as {@link #verifyJarLinkage(File, String)}, but duplicate class definitions that
     * already exist in {@code originalJar} are tolerated up to their stock multiplicity.
     * Ported ROMs often ship framework jars where a class is defined in two DEX entries
     * (ART loads the first one); the patcher did not create those, so they must not abort
     * the install, whereas intra-DEX duplicates, 3rd-copy spills, and targetPrefix duplicates
     * are always rejected.
     */
    public static boolean verifyJarLinkage(File jarFile, String targetPrefix, File originalJar) {
        if (jarFile == null || !jarFile.exists()) {
            System.err.println("[LinkageVerifier] Error: Target JAR does not exist: " + jarFile);
            return false;
        }

        try {
            final ViolationCollector violations = new ViolationCollector();
            final Set<String> targetDefinedClasses = new HashSet<>();
            final Map<String, Integer> definedMethodFlags = new HashMap<>();
            final Map<String, Integer> definedFieldFlags = new HashMap<>();
            final Map<String, String> targetSuperclass = new HashMap<>();
            final Map<String, List<String>> targetInterfaces = new HashMap<>();

            // Stock duplicate multiplicity map (only classes occurring >1 time in originalJar)
            final Map<String, Integer> stockDuplicateCounts = collectDuplicateClassCounts(originalJar);
            if (!stockDuplicateCounts.isEmpty()) {
                System.out.println("  -> [INFO] " + stockDuplicateCounts.size()
                    + " duplicate class definition(s) already present in stock " + jarFile.getName() + " (tolerated at stock count)");
            }

            // Phase 1: Streaming structural cataloging, Duplicate ClassDef checks, and 64K Table bounds
            final Map<String, Integer> classDefCounts = new HashMap<>();
            final Map<String, String> firstClassDex = new HashMap<>();
            final int[] dexEntryCount = { 0 };

            forEachDexEntry(jarFile, new DexVisitor() {
                @Override
                public void visit(String entryName, DexBackedDexFile df) {
                    dexEntryCount[0]++;

                    // 64K Table Section Bounds Check
                    // Per DEX format & DexWriter.hasOverflowed(): method_ids/field_ids/call_sites/method_handles
                    // allow up to 65,536 entries (0..65535); type_ids/proto_ids reserve 0xFFFF (kDexNoIndex16) -> 65,535.
                    int methodCount = df.getMethodSection().size();
                    int fieldCount = df.getFieldSection().size();
                    int typeCount = df.getTypeSection().size();
                    int protoCount = df.getProtoSection().size();
                    int callSiteCount = df.getCallSiteSection().size();
                    int methodHandleCount = df.getMethodHandleSection().size();

                    if (methodCount > 65536) {
                        violations.add("TABLE OVERFLOW in " + entryName + ": method section size ("
                            + methodCount + ") exceeds Dalvik 16-bit limit (65536)");
                    }
                    if (fieldCount > 65536) {
                        violations.add("TABLE OVERFLOW in " + entryName + ": field section size ("
                            + fieldCount + ") exceeds Dalvik 16-bit limit (65536)");
                    }
                    if (typeCount > 65535) {
                        violations.add("TABLE OVERFLOW in " + entryName + ": type section size ("
                            + typeCount + ") exceeds Dalvik 16-bit limit (65535)");
                    }
                    if (protoCount > 65535) {
                        violations.add("TABLE OVERFLOW in " + entryName + ": proto section size ("
                            + protoCount + ") exceeds Dalvik 16-bit limit (65535)");
                    }
                    if (callSiteCount > 65536) {
                        violations.add("TABLE OVERFLOW in " + entryName + ": call_site section size ("
                            + callSiteCount + ") exceeds Dalvik 16-bit limit (65536)");
                    }
                    if (methodHandleCount > 65536) {
                        violations.add("TABLE OVERFLOW in " + entryName + ": method_handle section size ("
                            + methodHandleCount + ") exceeds Dalvik 16-bit limit (65536)");
                    }

                    Set<String> seenInCurrentDex = new HashSet<>();
                    for (ClassDef cd : df.getClasses()) {
                        String classType = cd.getType();

                        // Intra-DEX duplicates are always fatal in ART dex_file_verifier.
                        if (!seenInCurrentDex.add(classType)) {
                            violations.add("INTRA-DEX DUPLICATE CLASS DEFINITION: " + classType
                                + " is defined multiple times inside " + entryName);
                        }

                        Integer prevCount = classDefCounts.get(classType);
                        int newCount = (prevCount == null ? 0 : prevCount.intValue()) + 1;
                        classDefCounts.put(classType, Integer.valueOf(newCount));
                        if (newCount == 1) {
                            firstClassDex.put(classType, entryName);
                        } else {
                            boolean isProtectedTarget = matchesTarget(classType, targetPrefix)
                                || DexUtils.isFcmWakeFilterType(classType);
                            int allowedCount = isProtectedTarget ? 1
                                : (stockDuplicateCounts.containsKey(classType)
                                    ? stockDuplicateCounts.get(classType).intValue() : 1);
                            if (newCount > allowedCount) {
                                violations.add("DUPLICATE CLASS DEFINITION: " + classType
                                    + " is defined " + newCount + " times (first in " + firstClassDex.get(classType)
                                    + ", also in " + entryName + "; allowed " + allowedCount + ")");
                            }
                        }

                        // Only retain targetPrefix class metadata across phases to avoid holding 50K+ framework strings.
                        if (matchesTarget(classType, targetPrefix)) {
                            targetDefinedClasses.add(classType);
                            if (cd.getSuperclass() != null) {
                                targetSuperclass.put(classType, cd.getSuperclass());
                            }
                            List<String> ifaces = cd.getInterfaces();
                            if (ifaces != null && !ifaces.isEmpty()) {
                                targetInterfaces.put(classType, new ArrayList<>(ifaces));
                            }
                            for (Method m : cd.getMethods()) {
                                String sig = buildMethodSig(classType, m.getName(), m.getParameterTypes(), m.getReturnType());
                                definedMethodFlags.put(sig, Integer.valueOf(m.getAccessFlags()));
                            }
                            for (Field f : cd.getFields()) {
                                String sig = classType + "->" + f.getName() + ":" + f.getType();
                                definedFieldFlags.put(sig, Integer.valueOf(f.getAccessFlags()));
                            }
                        }
                    }
                }
            });

            // Release Phase 1 full-JAR class maps before Phase 2 bytecode verification to minimize heap footprint.
            classDefCounts.clear();
            firstClassDex.clear();
            stockDuplicateCounts.clear();

            if (dexEntryCount[0] == 0) {
                violations.add("EMPTY JAR: no DEX entries found in " + jarFile.getName());
            }

            // Phase 2 & 3: Streaming Dalvik Register/CFG/TryBlock Verification & Target Linkage Check
            forEachDexEntry(jarFile, new DexVisitor() {
                @Override
                public void visit(String entryName, DexBackedDexFile df) {
                    for (ClassDef cd : df.getClasses()) {
                        String ownerClass = cd.getType();
                        verifyClassLevelRefs(ownerClass, cd, targetPrefix, targetDefinedClasses, violations);
                        for (Method m : cd.getMethods()) {
                            verifyMethod(ownerClass, m, targetPrefix,
                                targetDefinedClasses, definedMethodFlags, definedFieldFlags,
                                targetSuperclass, targetInterfaces, violations);
                        }
                    }
                }
            });

            if (!violations.isEmpty()) {
                System.err.println("=================================================");
                System.err.println("[!] FATAL LINKAGE & INTEGRITY CHECK FAILED: " + jarFile.getName());
                System.err.println("    " + violations.totalCount + " critical bytecode/structural violation(s) detected"
                    + (violations.totalCount > violations.items.size()
                        ? " (showing first " + violations.items.size() + "):" : "!"));
                for (String v : violations.items) {
                    System.err.println("    -> " + v);
                }
                System.err.println("=================================================");
                return false;
            }

            System.out.println("  -> [PASS] Bytecode linkage & structural integrity verified for " + jarFile.getName());
            return true;

        } catch (Throwable t) {
            System.err.println("[LinkageVerifier] Fatal error during linkage verification: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            t.printStackTrace();
            return false;
        }
    }

    private static void forEachDexEntry(File jarFile, DexVisitor visitor) throws IOException {
        try (ZipFile zip = new ZipFile(jarFile)) {
            List<ZipEntry> dexEntries = new ArrayList<>();
            Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                ZipEntry entry = en.nextElement();
                String name = entry.getName();
                if (name.endsWith(".dex") && !name.contains("/")) {
                    dexEntries.add(entry);
                }
            }
            Collections.sort(dexEntries, new Comparator<ZipEntry>() {
                @Override
                public int compare(ZipEntry a, ZipEntry b) {
                    int idxCmp = Integer.compare(DexUtils.parseDexIndex(a.getName()), DexUtils.parseDexIndex(b.getName()));
                    return idxCmp != 0 ? idxCmp : a.getName().compareTo(b.getName());
                }
            });

            byte[] buf = new byte[65536];
            for (ZipEntry entry : dexEntries) {
                byte[] dexBytes = readEntryBytes(zip, entry, buf);
                DexBackedDexFile df = new DexBackedDexFile(null, dexBytes);
                visitor.visit(entry.getName(), df);
                // Let df and dexBytes become eligible for GC before reading the next DEX entry.
            }
            return;
        } catch (java.util.zip.ZipException notAZip) {
            // Fallback for standalone raw .dex files
            MultiDexContainer<? extends DexBackedDexFile> container =
                DexFileFactory.loadDexContainer(jarFile, null);
            for (String entryName : container.getDexEntryNames()) {
                MultiDexContainer.DexEntry<? extends DexBackedDexFile> de = container.getEntry(entryName);
                if (de == null) continue;
                visitor.visit(entryName, de.getDexFile());
            }
        }
    }

    private static byte[] readEntryBytes(ZipFile zip, ZipEntry entry, byte[] buf) throws IOException {
        long size = entry.getSize();
        int initCap = (size > 0 && size <= Integer.MAX_VALUE) ? (int) size : 65536;
        try (InputStream is = zip.getInputStream(entry);
             ByteArrayOutputStream baos = new ByteArrayOutputStream(initCap)) {
            int n;
            while ((n = is.read(buf)) != -1) {
                baos.write(buf, 0, n);
            }
            return baos.toByteArray();
        }
    }

    private static void verifyClassLevelRefs(String ownerClass,
                                             ClassDef cd,
                                             String targetPrefix,
                                             Set<String> targetDefinedClasses,
                                             ViolationCollector violations) {
        if (targetPrefix == null || targetPrefix.isEmpty()) return;
        checkTypeRef(ownerClass, "superclass", cd.getSuperclass(), targetPrefix, targetDefinedClasses, violations);
        for (String iface : cd.getInterfaces()) {
            checkTypeRef(ownerClass, "interface", iface, targetPrefix, targetDefinedClasses, violations);
        }
        for (Field f : cd.getFields()) {
            checkTypeRef(ownerClass + "->" + f.getName(), "field type", f.getType(), targetPrefix, targetDefinedClasses, violations);
        }
    }

    private static void verifyMethod(String ownerClass,
                                     Method m,
                                     String targetPrefix,
                                     Set<String> targetDefinedClasses,
                                     Map<String, Integer> definedMethodFlags,
                                     Map<String, Integer> definedFieldFlags,
                                     Map<String, String> targetSuperclass,
                                     Map<String, List<String>> targetInterfaces,
                                     ViolationCollector violations) {
        String methodLabel = ownerClass + "->" + m.getName();

        if (targetPrefix != null && !targetPrefix.isEmpty()) {
            checkTypeRef(methodLabel, "return type", m.getReturnType(), targetPrefix, targetDefinedClasses, violations);
            for (CharSequence pt : m.getParameterTypes()) {
                checkTypeRef(methodLabel, "parameter type", pt.toString(), targetPrefix, targetDefinedClasses, violations);
            }
        }

        MethodImplementation impl = m.getImplementation();
        boolean isAbstractOrNative = AccessFlags.ABSTRACT.isSet(m.getAccessFlags())
            || AccessFlags.NATIVE.isSet(m.getAccessFlags());
        if (impl == null) {
            if (!isAbstractOrNative) {
                violations.add("MISSING IMPLEMENTATION in concrete method " + methodLabel);
            }
            return;
        }
        if (isAbstractOrNative) {
            violations.add("UNEXPECTED IMPLEMENTATION in abstract/native method " + methodLabel);
            return;
        }

        int maxReg = impl.getRegisterCount();
        int insSize = DexUtils.paramRegCount(m);
        if (insSize > maxReg) {
            violations.add("REGISTER FRAME UNDERFLOW in " + methodLabel
                + ": ins_size (" + insSize + ") > registerCount (" + maxReg + ")");
        }

        BitSet validInsnStarts = new BitSet();
        BitSet validExecStarts = new BitSet();
        Map<Integer, Instruction> payloads = null;
        List<int[]> pendingOffsets = null; // {insAddr, opcodeOrdinal, codeOffset}
        List<Integer> moveExceptionAddrs = null;

        int codeAddr = 0;
        Instruction prevIns = null;
        Instruction lastIns = null;
        String retType = m.getReturnType();

        for (Instruction ins : impl.getInstructions()) {
            Opcode op = ins.getOpcode();
            validInsnStarts.set(codeAddr);

            if (ins instanceof UnknownInstruction) {
                violations.add("UNKNOWN INSTRUCTION in " + methodLabel + " @" + codeAddr
                    + ": opcode 0x" + Integer.toHexString(((UnknownInstruction) ins).getOriginalOpcode()));
                codeAddr += Math.max(1, ins.getCodeUnits());
                prevIns = ins;
                lastIns = ins;
                continue;
            }
            if (op == null || op.odexOnly()) {
                violations.add("INVALID/ODEX-ONLY OPCODE in " + methodLabel + " @" + codeAddr + ": " + op);
            }

            if (ins instanceof PayloadInstruction) {
                if (payloads == null) payloads = new HashMap<>(4);
                payloads.put(Integer.valueOf(codeAddr), ins);
                codeAddr += ins.getCodeUnits();
                prevIns = ins;
                lastIns = ins;
                continue;
            }
            validExecStarts.set(codeAddr);

            // Return instruction compatibility with declared method return type
            if (op == Opcode.RETURN_VOID) {
                if (!"V".equals(retType)) {
                    violations.add("RETURN TYPE MISMATCH in " + methodLabel + " @" + codeAddr
                        + ": return-void in method returning " + retType);
                }
            } else if (op == Opcode.RETURN_OBJECT) {
                if (!(retType.startsWith("L") || retType.startsWith("["))) {
                    violations.add("RETURN TYPE MISMATCH in " + methodLabel + " @" + codeAddr
                        + ": return-object in method returning " + retType);
                }
            } else if (op == Opcode.RETURN_WIDE) {
                if (!"J".equals(retType) && !"D".equals(retType)) {
                    violations.add("RETURN TYPE MISMATCH in " + methodLabel + " @" + codeAddr
                        + ": return-wide in method returning " + retType);
                }
            } else if (op == Opcode.RETURN) {
                if ("V".equals(retType) || "J".equals(retType) || "D".equals(retType)
                        || retType.startsWith("L") || retType.startsWith("[")) {
                    violations.add("RETURN TYPE MISMATCH in " + methodLabel + " @" + codeAddr
                        + ": return in method returning " + retType);
                }
            }

            // move-result* must immediately follow a compatible invoke-* or filled-new-array*
            if (op == Opcode.MOVE_RESULT || op == Opcode.MOVE_RESULT_WIDE || op == Opcode.MOVE_RESULT_OBJECT) {
                verifyMoveResult(methodLabel, codeAddr, op, prevIns, violations);
            } else if (op == Opcode.MOVE_EXCEPTION) {
                if (moveExceptionAddrs == null) moveExceptionAddrs = new ArrayList<>(4);
                moveExceptionAddrs.add(Integer.valueOf(codeAddr));
            }

            // Verify register operand bounds against allocated code item registerCount (including wide pairs)
            if (ins instanceof OneRegisterInstruction) {
                int rA = ((OneRegisterInstruction) ins).getRegisterA();
                int topA = isWideRegA(op) ? (rA + 1) : rA;
                if (rA < 0 || topA >= maxReg) {
                    violations.add("REGISTER OVERFLOW in " + methodLabel
                        + ": register v" + rA + (topA != rA ? "..v" + topA : "")
                        + " outside registerCount (" + maxReg + ")");
                }
            }
            if (ins instanceof TwoRegisterInstruction) {
                int rB = ((TwoRegisterInstruction) ins).getRegisterB();
                int topB = isWideRegB(op) ? (rB + 1) : rB;
                if (rB < 0 || topB >= maxReg) {
                    violations.add("REGISTER OVERFLOW in " + methodLabel
                        + ": register v" + rB + (topB != rB ? "..v" + topB : "")
                        + " outside registerCount (" + maxReg + ")");
                }
            }
            if (ins instanceof ThreeRegisterInstruction) {
                int rC = ((ThreeRegisterInstruction) ins).getRegisterC();
                int topC = isWideRegC(op) ? (rC + 1) : rC;
                if (rC < 0 || topC >= maxReg) {
                    violations.add("REGISTER OVERFLOW in " + methodLabel
                        + ": register v" + rC + (topC != rC ? "..v" + topC : "")
                        + " outside registerCount (" + maxReg + ")");
                }
            }
            if (ins instanceof FiveRegisterInstruction) {
                FiveRegisterInstruction fri = (FiveRegisterInstruction) ins;
                int rc = fri.getRegisterCount();
                if (rc < 0 || rc > 5) {
                    violations.add("INVALID REGISTER COUNT in " + methodLabel + " @" + codeAddr
                        + ": " + op.name + " FiveRegisterInstruction registerCount (" + rc + ") exceeds format limit 5");
                } else {
                    if (rc > 0 && (fri.getRegisterC() < 0 || fri.getRegisterC() >= maxReg)) {
                        violations.add("REGISTER OVERFLOW in " + methodLabel
                            + ": registerC v" + fri.getRegisterC() + " >= " + maxReg);
                    }
                    if (rc > 1 && (fri.getRegisterD() < 0 || fri.getRegisterD() >= maxReg)) {
                        violations.add("REGISTER OVERFLOW in " + methodLabel
                            + ": registerD v" + fri.getRegisterD() + " >= " + maxReg);
                    }
                    if (rc > 2 && (fri.getRegisterE() < 0 || fri.getRegisterE() >= maxReg)) {
                        violations.add("REGISTER OVERFLOW in " + methodLabel
                            + ": registerE v" + fri.getRegisterE() + " >= " + maxReg);
                    }
                    if (rc > 3 && (fri.getRegisterF() < 0 || fri.getRegisterF() >= maxReg)) {
                        violations.add("REGISTER OVERFLOW in " + methodLabel
                            + ": registerF v" + fri.getRegisterF() + " >= " + maxReg);
                    }
                    if (rc > 4 && (fri.getRegisterG() < 0 || fri.getRegisterG() >= maxReg)) {
                        violations.add("REGISTER OVERFLOW in " + methodLabel
                            + ": registerG v" + fri.getRegisterG() + " >= " + maxReg);
                    }
                }
            }
            if (ins instanceof RegisterRangeInstruction) {
                RegisterRangeInstruction rri = (RegisterRangeInstruction) ins;
                int start = rri.getStartRegister();
                int count = rri.getRegisterCount();
                if (start < 0 || count < 0 || (count > 0 && ((long) start + (long) count) > maxReg)) {
                    violations.add("RANGE OVERFLOW in " + methodLabel
                        + ": v" + start + "..v" + (start + count - 1) + " exceeds registerCount (" + maxReg + ")");
                }
            }

            // Invoke argument register count & 35c wide-pair verification
            verifyInvokeArgs(methodLabel, codeAddr, ins, op, violations);

            // Record OffsetInstruction targets for validation once totalCodeUnits is known
            if (ins instanceof OffsetInstruction) {
                if (pendingOffsets == null) pendingOffsets = new ArrayList<>(8);
                pendingOffsets.add(new int[] { codeAddr, op.ordinal(), ((OffsetInstruction) ins).getCodeOffset() });
            }

            // Phase 3: Inspect all references targeting targetPrefix
            if (ins instanceof ReferenceInstruction && targetPrefix != null && !targetPrefix.isEmpty()) {
                Reference ref = ((ReferenceInstruction) ins).getReference();
                verifyReference(ownerClass, methodLabel, op, ref, targetPrefix,
                    targetDefinedClasses, definedMethodFlags, definedFieldFlags,
                    targetSuperclass, targetInterfaces, violations);
                if (ins instanceof DualReferenceInstruction) {
                    Reference ref2 = ((DualReferenceInstruction) ins).getReference2();
                    verifyReference(ownerClass, methodLabel, op, ref2, targetPrefix,
                        targetDefinedClasses, definedMethodFlags, definedFieldFlags,
                        targetSuperclass, targetInterfaces, violations);
                }
            }

            codeAddr += ins.getCodeUnits();
            prevIns = ins;
            lastIns = ins;
        }

        int totalCodeUnits = codeAddr;
        if (totalCodeUnits == 0) {
            violations.add("EMPTY CODE ITEM in " + methodLabel);
            return;
        }
        if (lastIns != null && !(lastIns instanceof PayloadInstruction)
                && lastIns.getOpcode() != null && lastIns.getOpcode().canContinue()) {
            violations.add("METHOD FALL-THROUGH in " + methodLabel
                + ": final instruction " + lastIns.getOpcode().name + " can fall off end of code_item");
        }

        // Validate branch & payload offsets
        if (pendingOffsets != null) {
            Opcode[] allOps = Opcode.values();
            for (int[] rec : pendingOffsets) {
                int insAddr = rec[0];
                Opcode op = allOps[rec[1]];
                long targetLong = (long) insAddr + (long) rec[2];
                if (targetLong < 0 || targetLong >= totalCodeUnits) {
                    violations.add("INVALID BRANCH/PAYLOAD OFFSET in " + methodLabel + " @" + insAddr
                        + ": " + op.name + " target @" + targetLong + " outside code size " + totalCodeUnits);
                    continue;
                }
                int target = (int) targetLong;
                if (op == Opcode.PACKED_SWITCH || op == Opcode.SPARSE_SWITCH) {
                    Instruction p = payloads != null ? payloads.get(Integer.valueOf(target)) : null;
                    Opcode expectedPayload = (op == Opcode.PACKED_SWITCH)
                        ? Opcode.PACKED_SWITCH_PAYLOAD : Opcode.SPARSE_SWITCH_PAYLOAD;
                    if (!(p instanceof SwitchPayload) || p.getOpcode() != expectedPayload) {
                        violations.add("INVALID SWITCH PAYLOAD in " + methodLabel + " @" + insAddr
                            + ": " + op.name + " target @" + target + " is not " + expectedPayload.name);
                    } else {
                        for (SwitchElement el : ((SwitchPayload) p).getSwitchElements()) {
                            long caseTarget = (long) insAddr + (long) el.getOffset();
                            if (caseTarget < 0 || caseTarget >= totalCodeUnits || !validExecStarts.get((int) caseTarget)) {
                                violations.add("INVALID SWITCH CASE TARGET in " + methodLabel + " @" + insAddr
                                    + ": case target @" + caseTarget + " is not a valid instruction boundary");
                            }
                        }
                    }
                } else if (op == Opcode.FILL_ARRAY_DATA) {
                    Instruction p = payloads != null ? payloads.get(Integer.valueOf(target)) : null;
                    if (p == null || p.getOpcode() != Opcode.ARRAY_PAYLOAD) {
                        violations.add("INVALID ARRAY PAYLOAD in " + methodLabel + " @" + insAddr
                            + ": fill-array-data target @" + target + " is not ARRAY_PAYLOAD");
                    }
                } else if (!validExecStarts.get(target)) {
                    violations.add("INVALID BRANCH TARGET in " + methodLabel + " @" + insAddr
                        + ": " + op.name + " target @" + target + " is not an executable instruction boundary");
                }
            }
        }

        // Verify TryBlock & ExceptionHandler code-unit bounds, overflow safety, ordering, and handler targets
        BitSet handlerTargets = moveExceptionAddrs != null ? new BitSet(totalCodeUnits) : null;
        long prevTbEnd = 0L;
        for (TryBlock<? extends ExceptionHandler> tb : impl.getTryBlocks()) {
            long tbStart = tb.getStartCodeAddress();
            long tbLen = tb.getCodeUnitCount();
            long tbEnd = tbStart + tbLen;
            if (tbStart < 0L || tbLen <= 0L || tbEnd > totalCodeUnits) {
                violations.add("INVALID TRY BLOCK in " + methodLabel
                    + ": range [" + tbStart + ", " + tbEnd + ") outside code size " + totalCodeUnits);
            } else {
                if (tbStart < prevTbEnd) {
                    violations.add("OVERLAPPING/UNSORTED TRY BLOCK in " + methodLabel
                        + ": start @" + tbStart + " precedes previous try end @" + prevTbEnd);
                }
                if (!validExecStarts.get((int) tbStart)) {
                    violations.add("MISALIGNED TRY START in " + methodLabel
                        + ": start @" + tbStart + " is not an instruction boundary");
                }
                if (tbEnd < totalCodeUnits && !validInsnStarts.get((int) tbEnd)) {
                    violations.add("MISALIGNED TRY END in " + methodLabel
                        + ": end @" + tbEnd + " is not an instruction boundary");
                }
                prevTbEnd = tbEnd;
            }
            List<? extends ExceptionHandler> handlers = tb.getExceptionHandlers();
            if (handlers == null || handlers.isEmpty()) {
                violations.add("EMPTY TRY HANDLERS in " + methodLabel + " for try @" + tbStart);
                continue;
            }
            for (ExceptionHandler eh : handlers) {
                int handlerAddr = eh.getHandlerCodeAddress();
                if (handlerAddr < 0 || handlerAddr >= totalCodeUnits || !validExecStarts.get(handlerAddr)) {
                    violations.add("INVALID CATCH HANDLER in " + methodLabel
                        + ": handler @" + handlerAddr + " outside valid instructions (code size " + totalCodeUnits + ")");
                } else if (handlerTargets != null) {
                    handlerTargets.set(handlerAddr);
                }
                if (targetPrefix != null && !targetPrefix.isEmpty()) {
                    checkTypeRef(methodLabel, "catch handler type", eh.getExceptionType(),
                        targetPrefix, targetDefinedClasses, violations);
                }
            }
        }

        if (moveExceptionAddrs != null) {
            for (Integer addr : moveExceptionAddrs) {
                if (handlerTargets == null || !handlerTargets.get(addr.intValue())) {
                    violations.add("MISPLACED MOVE_EXCEPTION in " + methodLabel + " @" + addr
                        + ": not at the entry of any exception handler");
                }
            }
        }
    }

    private static void verifyMoveResult(String methodLabel,
                                         int codeAddr,
                                         Opcode op,
                                         Instruction prevIns,
                                         ViolationCollector violations) {
        if (prevIns == null || prevIns.getOpcode() == null) {
            violations.add("ORPHAN MOVE_RESULT in " + methodLabel + " @" + codeAddr
                + ": " + op.name + " has no preceding invoke/filled-new-array");
            return;
        }
        Opcode prevOp = prevIns.getOpcode();
        if (prevOp == Opcode.FILLED_NEW_ARRAY || prevOp == Opcode.FILLED_NEW_ARRAY_RANGE) {
            if (op != Opcode.MOVE_RESULT_OBJECT) {
                violations.add("MOVE_RESULT TYPE MISMATCH in " + methodLabel + " @" + codeAddr
                    + ": " + op.name + " after " + prevOp.name + " (expected move-result-object)");
            }
            return;
        }
        String invokeRet = getInvokeReturnType(prevIns, prevOp);
        if (invokeRet == null) {
            violations.add("ORPHAN MOVE_RESULT in " + methodLabel + " @" + codeAddr
                + ": " + op.name + " preceded by non-invoke " + prevOp.name);
            return;
        }
        if ("V".equals(invokeRet)) {
            violations.add("MOVE_RESULT AFTER VOID in " + methodLabel + " @" + codeAddr
                + ": " + op.name + " after void invoke");
        } else if (op == Opcode.MOVE_RESULT_OBJECT) {
            if (!(invokeRet.startsWith("L") || invokeRet.startsWith("["))) {
                violations.add("MOVE_RESULT TYPE MISMATCH in " + methodLabel + " @" + codeAddr
                    + ": move-result-object after invoke returning " + invokeRet);
            }
        } else if (op == Opcode.MOVE_RESULT_WIDE) {
            if (!"J".equals(invokeRet) && !"D".equals(invokeRet)) {
                violations.add("MOVE_RESULT TYPE MISMATCH in " + methodLabel + " @" + codeAddr
                    + ": move-result-wide after invoke returning " + invokeRet);
            }
        } else if (op == Opcode.MOVE_RESULT) {
            if ("J".equals(invokeRet) || "D".equals(invokeRet)
                    || invokeRet.startsWith("L") || invokeRet.startsWith("[")) {
                violations.add("MOVE_RESULT TYPE MISMATCH in " + methodLabel + " @" + codeAddr
                    + ": move-result after invoke returning " + invokeRet);
            }
        }
    }

    private static String getInvokeReturnType(Instruction ins, Opcode op) {
        if (!(ins instanceof ReferenceInstruction)) return null;
        switch (op) {
            case INVOKE_VIRTUAL:
            case INVOKE_SUPER:
            case INVOKE_DIRECT:
            case INVOKE_STATIC:
            case INVOKE_INTERFACE:
            case INVOKE_VIRTUAL_RANGE:
            case INVOKE_SUPER_RANGE:
            case INVOKE_DIRECT_RANGE:
            case INVOKE_STATIC_RANGE:
            case INVOKE_INTERFACE_RANGE: {
                Reference ref = ((ReferenceInstruction) ins).getReference();
                return (ref instanceof MethodReference) ? ((MethodReference) ref).getReturnType() : null;
            }
            case INVOKE_POLYMORPHIC:
            case INVOKE_POLYMORPHIC_RANGE: {
                if (ins instanceof DualReferenceInstruction) {
                    Reference ref2 = ((DualReferenceInstruction) ins).getReference2();
                    if (ref2 instanceof MethodProtoReference) {
                        return ((MethodProtoReference) ref2).getReturnType();
                    }
                }
                return null;
            }
            case INVOKE_CUSTOM:
            case INVOKE_CUSTOM_RANGE: {
                Reference ref = ((ReferenceInstruction) ins).getReference();
                if (ref instanceof CallSiteReference) {
                    MethodProtoReference proto = ((CallSiteReference) ref).getMethodProto();
                    return proto != null ? proto.getReturnType() : null;
                }
                return null;
            }
            default:
                return null;
        }
    }

    private static void verifyInvokeArgs(String methodLabel,
                                         int codeAddr,
                                         Instruction ins,
                                         Opcode op,
                                         ViolationCollector violations) {
        if (op == null || !(ins instanceof ReferenceInstruction)) return;
        boolean hasReceiver;
        List<? extends CharSequence> paramTypes;
        String calleeDesc;
        switch (op) {
            case INVOKE_VIRTUAL:
            case INVOKE_SUPER:
            case INVOKE_DIRECT:
            case INVOKE_INTERFACE:
            case INVOKE_VIRTUAL_RANGE:
            case INVOKE_SUPER_RANGE:
            case INVOKE_DIRECT_RANGE:
            case INVOKE_INTERFACE_RANGE: {
                Reference ref = ((ReferenceInstruction) ins).getReference();
                if (!(ref instanceof MethodReference)) return;
                MethodReference mr = (MethodReference) ref;
                hasReceiver = true;
                paramTypes = mr.getParameterTypes();
                calleeDesc = mr.getDefiningClass() + "->" + mr.getName();
                break;
            }
            case INVOKE_STATIC:
            case INVOKE_STATIC_RANGE: {
                Reference ref = ((ReferenceInstruction) ins).getReference();
                if (!(ref instanceof MethodReference)) return;
                MethodReference mr = (MethodReference) ref;
                hasReceiver = false;
                paramTypes = mr.getParameterTypes();
                calleeDesc = mr.getDefiningClass() + "->" + mr.getName();
                break;
            }
            case INVOKE_POLYMORPHIC:
            case INVOKE_POLYMORPHIC_RANGE: {
                if (!(ins instanceof DualReferenceInstruction)) return;
                Reference ref2 = ((DualReferenceInstruction) ins).getReference2();
                if (!(ref2 instanceof MethodProtoReference)) return;
                hasReceiver = true;
                paramTypes = ((MethodProtoReference) ref2).getParameterTypes();
                calleeDesc = "invoke-polymorphic";
                break;
            }
            case INVOKE_CUSTOM:
            case INVOKE_CUSTOM_RANGE: {
                Reference ref = ((ReferenceInstruction) ins).getReference();
                if (!(ref instanceof CallSiteReference)) return;
                MethodProtoReference proto = ((CallSiteReference) ref).getMethodProto();
                if (proto == null) return;
                hasReceiver = false;
                paramTypes = proto.getParameterTypes();
                calleeDesc = "invoke-custom";
                break;
            }
            default:
                return;
        }

        int expectedRegs = hasReceiver ? 1 : 0;
        for (CharSequence pt : paramTypes) {
            String s = pt.toString();
            expectedRegs += ("J".equals(s) || "D".equals(s)) ? 2 : 1;
        }

        if (ins instanceof FiveRegisterInstruction) {
            FiveRegisterInstruction fri = (FiveRegisterInstruction) ins;
            int actualRegs = fri.getRegisterCount();
            if (actualRegs != expectedRegs) {
                violations.add("INVOKE ARGUMENT COUNT MISMATCH in " + methodLabel + " @" + codeAddr
                    + ": " + op.name + " passes " + actualRegs + " reg(s), expected " + expectedRegs
                    + " for " + calleeDesc);
            } else if (actualRegs <= 5) {
                // Verify consecutive register pairs for wide (J/D) arguments in format 35c/45cc
                int slot = hasReceiver ? 1 : 0;
                for (CharSequence pt : paramTypes) {
                    String s = pt.toString();
                    if ("J".equals(s) || "D".equals(s)) {
                        int low = getFiveRegAt(fri, slot);
                        int high = getFiveRegAt(fri, slot + 1);
                        if (high != low + 1) {
                            violations.add("NON-CONSECUTIVE WIDE INVOKE PAIR in " + methodLabel + " @" + codeAddr
                                + ": " + op.name + " passes v" + low + ", v" + high + " for " + calleeDesc);
                        }
                        slot += 2;
                    } else {
                        slot += 1;
                    }
                }
            }
        } else if (ins instanceof RegisterRangeInstruction) {
            int actualRegs = ((RegisterRangeInstruction) ins).getRegisterCount();
            if (actualRegs != expectedRegs) {
                violations.add("INVOKE RANGE ARGUMENT COUNT MISMATCH in " + methodLabel + " @" + codeAddr
                    + ": " + op.name + " passes " + actualRegs + " reg(s), expected " + expectedRegs
                    + " for " + calleeDesc);
            }
        }
    }

    private static int getFiveRegAt(FiveRegisterInstruction fri, int slot) {
        switch (slot) {
            case 0: return fri.getRegisterC();
            case 1: return fri.getRegisterD();
            case 2: return fri.getRegisterE();
            case 3: return fri.getRegisterF();
            case 4: return fri.getRegisterG();
            default: return -1;
        }
    }

    private static void verifyReference(String ownerClass,
                                        String methodLabel,
                                        Opcode op,
                                        Reference ref,
                                        String targetPrefix,
                                        Set<String> targetDefinedClasses,
                                        Map<String, Integer> definedMethodFlags,
                                        Map<String, Integer> definedFieldFlags,
                                        Map<String, String> targetSuperclass,
                                        Map<String, List<String>> targetInterfaces,
                                        ViolationCollector violations) {
        if (ref == null) return;
        if (ref instanceof TypeReference) {
            checkTypeRef(methodLabel, "type", ((TypeReference) ref).getType(),
                targetPrefix, targetDefinedClasses, violations);
        } else if (ref instanceof MethodReference) {
            verifyMethodReference(ownerClass, methodLabel, op, (MethodReference) ref, targetPrefix,
                targetDefinedClasses, definedMethodFlags, targetSuperclass, targetInterfaces, violations);
        } else if (ref instanceof FieldReference) {
            verifyFieldReference(ownerClass, methodLabel, op, (FieldReference) ref, targetPrefix,
                targetDefinedClasses, definedFieldFlags, targetSuperclass, targetInterfaces, violations);
        } else if (ref instanceof MethodProtoReference) {
            MethodProtoReference proto = (MethodProtoReference) ref;
            checkTypeRef(methodLabel, "proto return type", proto.getReturnType(), targetPrefix, targetDefinedClasses, violations);
            for (CharSequence pt : proto.getParameterTypes()) {
                checkTypeRef(methodLabel, "proto param type", pt.toString(), targetPrefix, targetDefinedClasses, violations);
            }
        } else if (ref instanceof CallSiteReference) {
            CallSiteReference cs = (CallSiteReference) ref;
            verifyReference(ownerClass, methodLabel, op, cs.getMethodHandle(), targetPrefix,
                targetDefinedClasses, definedMethodFlags, definedFieldFlags, targetSuperclass, targetInterfaces, violations);
            verifyReference(ownerClass, methodLabel, op, cs.getMethodProto(), targetPrefix,
                targetDefinedClasses, definedMethodFlags, definedFieldFlags, targetSuperclass, targetInterfaces, violations);
        } else if (ref instanceof MethodHandleReference) {
            verifyReference(ownerClass, methodLabel, null, ((MethodHandleReference) ref).getMemberReference(), targetPrefix,
                targetDefinedClasses, definedMethodFlags, definedFieldFlags, targetSuperclass, targetInterfaces, violations);
        }
    }

    private static void verifyMethodReference(String ownerClass,
                                              String methodLabel,
                                              Opcode op,
                                              MethodReference mr,
                                              String targetPrefix,
                                              Set<String> targetDefinedClasses,
                                              Map<String, Integer> definedMethodFlags,
                                              Map<String, String> targetSuperclass,
                                              Map<String, List<String>> targetInterfaces,
                                              ViolationCollector violations) {
        checkTypeRef(methodLabel, "method return type", mr.getReturnType(), targetPrefix, targetDefinedClasses, violations);
        for (CharSequence pt : mr.getParameterTypes()) {
            checkTypeRef(methodLabel, "method param type", pt.toString(), targetPrefix, targetDefinedClasses, violations);
        }

        String rawDefClass = mr.getDefiningClass();
        String elemDefClass = stripArrayPrefix(rawDefClass);
        if (!matchesTarget(elemDefClass, targetPrefix)) {
            return;
        }
        // Array clone() / Object methods on [Lcom/...; arrays are inherited from java.lang.Object.
        if (rawDefClass.startsWith("[")) {
            if (!targetDefinedClasses.contains(elemDefClass)) {
                violations.add("Method " + methodLabel + " references array method on MISSING CLASS: " + rawDefClass);
                return;
            }
            String shortSig = buildShortMethodSig(mr.getName(), mr.getParameterTypes(), mr.getReturnType());
            if (!OBJECT_INSTANCE_METHODS.contains(shortSig)) {
                violations.add("Method " + methodLabel + " references UNDEFINED ARRAY METHOD: " + rawDefClass + "->" + shortSig);
            }
            return;
        }
        if (!targetDefinedClasses.contains(rawDefClass)) {
            violations.add("Method " + methodLabel + " references method on MISSING CLASS: " + rawDefClass);
            return;
        }

        String shortSig = buildShortMethodSig(mr.getName(), mr.getParameterTypes(), mr.getReturnType());
        Integer flags = resolveTargetMethodFlags(rawDefClass, shortSig, mr.getName(),
            definedMethodFlags, targetSuperclass, targetInterfaces);
        if (flags == null) {
            // Check whether inherited from java.lang.Object or an external framework superclass/interface
            boolean isStaticInvoke = (op == Opcode.INVOKE_STATIC || op == Opcode.INVOKE_STATIC_RANGE);
            if (!isStaticInvoke && !"<init>".equals(mr.getName()) && !"<clinit>".equals(mr.getName())) {
                if (OBJECT_INSTANCE_METHODS.contains(shortSig)
                        || hasExternalSuperOrInterface(rawDefClass, targetDefinedClasses, targetSuperclass, targetInterfaces)) {
                    return;
                }
            }
            violations.add("Method " + methodLabel + " references UNDEFINED METHOD: " + rawDefClass + "->" + shortSig);
            return;
        }

        if (op != null) {
            int f = flags.intValue();
            boolean targetIsStatic = AccessFlags.STATIC.isSet(f);
            boolean targetIsPrivate = AccessFlags.PRIVATE.isSet(f);
            boolean isCtor = "<init>".equals(mr.getName());
            if ("<clinit>".equals(mr.getName())) {
                violations.add("Method " + methodLabel + " illegally invokes <clinit> on " + rawDefClass);
            } else if (op == Opcode.INVOKE_STATIC || op == Opcode.INVOKE_STATIC_RANGE) {
                if (!targetIsStatic) {
                    violations.add("ACCESS/DISPATCH MISMATCH in " + methodLabel + ": " + op.name
                        + " targets non-static method " + rawDefClass + "->" + shortSig);
                }
            } else if (op == Opcode.INVOKE_VIRTUAL || op == Opcode.INVOKE_VIRTUAL_RANGE
                    || op == Opcode.INVOKE_SUPER || op == Opcode.INVOKE_SUPER_RANGE
                    || op == Opcode.INVOKE_INTERFACE || op == Opcode.INVOKE_INTERFACE_RANGE) {
                if (targetIsStatic || isCtor) {
                    violations.add("ACCESS/DISPATCH MISMATCH in " + methodLabel + ": " + op.name
                        + " targets static/ctor method " + rawDefClass + "->" + shortSig);
                }
            } else if (op == Opcode.INVOKE_DIRECT || op == Opcode.INVOKE_DIRECT_RANGE) {
                if (targetIsStatic) {
                    violations.add("ACCESS/DISPATCH MISMATCH in " + methodLabel + ": " + op.name
                        + " targets static method " + rawDefClass + "->" + shortSig);
                }
            }
            if (targetIsPrivate && !sameTopLevelClass(ownerClass, rawDefClass)) {
                violations.add("ILLEGAL PRIVATE METHOD ACCESS in " + methodLabel
                    + ": cannot access private " + rawDefClass + "->" + shortSig);
            }
        }
    }

    private static void verifyFieldReference(String ownerClass,
                                             String methodLabel,
                                             Opcode op,
                                             FieldReference fr,
                                             String targetPrefix,
                                             Set<String> targetDefinedClasses,
                                             Map<String, Integer> definedFieldFlags,
                                             Map<String, String> targetSuperclass,
                                             Map<String, List<String>> targetInterfaces,
                                             ViolationCollector violations) {
        checkTypeRef(methodLabel, "field ref type", fr.getType(), targetPrefix, targetDefinedClasses, violations);
        String defClass = fr.getDefiningClass();
        if (!matchesTarget(defClass, targetPrefix)) {
            return;
        }
        if (!targetDefinedClasses.contains(defClass)) {
            violations.add("Method " + methodLabel + " references field on MISSING CLASS: " + defClass);
            return;
        }
        String fieldTail = fr.getName() + ":" + fr.getType();
        Integer flags = resolveTargetFieldFlags(defClass, fieldTail, definedFieldFlags, targetSuperclass, targetInterfaces);
        if (flags == null) {
            if (hasExternalSuperOrInterface(defClass, targetDefinedClasses, targetSuperclass, targetInterfaces)) {
                return;
            }
            violations.add("Method " + methodLabel + " references UNDEFINED FIELD: " + defClass + "->" + fieldTail);
            return;
        }
        if (op != null) {
            int f = flags.intValue();
            boolean targetIsStatic = AccessFlags.STATIC.isSet(f);
            boolean targetIsPrivate = AccessFlags.PRIVATE.isSet(f);
            String opName = op.name();
            boolean isStaticOp = opName.startsWith("SGET") || opName.startsWith("SPUT");
            boolean isInstanceOp = opName.startsWith("IGET") || opName.startsWith("IPUT");
            if (isStaticOp && !targetIsStatic) {
                violations.add("FIELD ACCESS MISMATCH in " + methodLabel + ": " + op.name
                    + " targets instance field " + defClass + "->" + fieldTail);
            } else if (isInstanceOp && targetIsStatic) {
                violations.add("FIELD ACCESS MISMATCH in " + methodLabel + ": " + op.name
                    + " targets static field " + defClass + "->" + fieldTail);
            }
            if (targetIsPrivate && !sameTopLevelClass(ownerClass, defClass)) {
                violations.add("ILLEGAL PRIVATE FIELD ACCESS in " + methodLabel
                    + ": cannot access private " + defClass + "->" + fieldTail);
            }
        }
    }

    private static Integer resolveTargetMethodFlags(String startClass,
                                                    String shortSig,
                                                    String methodName,
                                                    Map<String, Integer> definedMethodFlags,
                                                    Map<String, String> targetSuperclass,
                                                    Map<String, List<String>> targetInterfaces) {
        Integer direct = definedMethodFlags.get(startClass + "->" + shortSig);
        if (direct != null || "<init>".equals(methodName) || "<clinit>".equals(methodName)) {
            return direct;
        }
        Set<String> visited = new HashSet<>();
        Deque<String> queue = new ArrayDeque<>();
        queue.add(startClass);
        while (!queue.isEmpty()) {
            String cls = queue.poll();
            if (cls == null || !visited.add(cls)) continue;
            Integer f = definedMethodFlags.get(cls + "->" + shortSig);
            if (f != null) return f;
            String sup = targetSuperclass.get(cls);
            if (sup != null) queue.add(sup);
            List<String> ifaces = targetInterfaces.get(cls);
            if (ifaces != null) queue.addAll(ifaces);
        }
        return null;
    }

    private static Integer resolveTargetFieldFlags(String startClass,
                                                   String fieldTail,
                                                   Map<String, Integer> definedFieldFlags,
                                                   Map<String, String> targetSuperclass,
                                                   Map<String, List<String>> targetInterfaces) {
        Set<String> visited = new HashSet<>();
        Deque<String> queue = new ArrayDeque<>();
        queue.add(startClass);
        while (!queue.isEmpty()) {
            String cls = queue.poll();
            if (cls == null || !visited.add(cls)) continue;
            Integer f = definedFieldFlags.get(cls + "->" + fieldTail);
            if (f != null) return f;
            String sup = targetSuperclass.get(cls);
            if (sup != null) queue.add(sup);
            List<String> ifaces = targetInterfaces.get(cls);
            if (ifaces != null) queue.addAll(ifaces);
        }
        return null;
    }

    private static boolean hasExternalSuperOrInterface(String startClass,
                                                       Set<String> targetDefinedClasses,
                                                       Map<String, String> targetSuperclass,
                                                       Map<String, List<String>> targetInterfaces) {
        Set<String> visited = new HashSet<>();
        Deque<String> queue = new ArrayDeque<>();
        queue.add(startClass);
        while (!queue.isEmpty()) {
            String cls = queue.poll();
            if (cls == null || !visited.add(cls)) continue;
            String sup = targetSuperclass.get(cls);
            if (sup != null && !"Ljava/lang/Object;".equals(sup)) {
                if (!targetDefinedClasses.contains(sup)) {
                    return true;
                }
                queue.add(sup);
            }
            List<String> ifaces = targetInterfaces.get(cls);
            if (ifaces != null) {
                for (String iface : ifaces) {
                    if (!targetDefinedClasses.contains(iface)) {
                        return true;
                    }
                    queue.add(iface);
                }
            }
        }
        return false;
    }

    private static void checkTypeRef(String context,
                                     String role,
                                     String rawType,
                                     String targetPrefix,
                                     Set<String> targetDefinedClasses,
                                     ViolationCollector violations) {
        if (rawType == null || rawType.isEmpty()) return;
        String elemType = stripArrayPrefix(rawType);
        if (matchesTarget(elemType, targetPrefix) && !targetDefinedClasses.contains(elemType)) {
            violations.add(context + " references MISSING CLASS (" + role + "): " + rawType);
        }
    }

    private static boolean sameTopLevelClass(String a, String b) {
        if (a == null || b == null) return false;
        if (a.equals(b)) return true;
        return topLevelPrefix(a).equals(topLevelPrefix(b));
    }

    private static String topLevelPrefix(String type) {
        int dollar = type.indexOf('$');
        if (dollar > 0) {
            return type.substring(0, dollar);
        }
        return type.endsWith(";") ? type.substring(0, type.length() - 1) : type;
    }

    private static String buildShortMethodSig(String name, List<? extends CharSequence> paramTypes, String retType) {
        StringBuilder sb = new StringBuilder(name).append('(');
        for (CharSequence pt : paramTypes) {
            sb.append(pt.toString());
        }
        sb.append(')').append(retType);
        return sb.toString();
    }

    private static String buildMethodSig(String classType, String name, List<? extends CharSequence> paramTypes, String retType) {
        StringBuilder sb = new StringBuilder(classType).append("->").append(name).append('(');
        for (CharSequence pt : paramTypes) {
            sb.append(pt.toString());
        }
        sb.append(')').append(retType);
        return sb.toString();
    }

    /**
     * Counts how many DEX entries define each duplicated class in {@code jarFile};
     * only retains classes with count > 1 to minimize heap usage.
     */
    private static Map<String, Integer> collectDuplicateClassCounts(File jarFile) {
        Map<String, Integer> duplicates = new HashMap<>();
        if (jarFile == null || !jarFile.exists()) return duplicates;
        try {
            final Map<String, Integer> counts = new HashMap<>();
            forEachDexEntry(jarFile, new DexVisitor() {
                @Override
                public void visit(String entryName, DexBackedDexFile df) {
                    // Track per-DEX distinct classes so stock intra-DEX duplicates never inflate tolerance
                    Set<String> seenInDex = new HashSet<>();
                    for (ClassDef cd : df.getClasses()) {
                        String t = cd.getType();
                        if (seenInDex.add(t)) {
                            Integer prev = counts.get(t);
                            counts.put(t, Integer.valueOf((prev == null ? 0 : prev.intValue()) + 1));
                        }
                    }
                }
            });
            for (Map.Entry<String, Integer> e : counts.entrySet()) {
                if (e.getValue().intValue() > 1) {
                    duplicates.put(e.getKey(), e.getValue());
                }
            }
        } catch (Throwable t) {
            System.err.println("[LinkageVerifier] Warning: could not read stock jar " + jarFile + ": " + t.getMessage());
        }
        return duplicates;
    }

    private static String stripArrayPrefix(String type) {
        if (type == null) return null;
        int i = 0;
        while (i < type.length() && type.charAt(i) == '[') {
            i++;
        }
        return i > 0 ? type.substring(i) : type;
    }

    private static boolean matchesTarget(String type, String targetPrefix) {
        if (type == null || targetPrefix == null) return false;
        String elem = stripArrayPrefix(type);
        String cleanPrefix = targetPrefix.endsWith(";") ? targetPrefix.substring(0, targetPrefix.length() - 1) : targetPrefix;
        return elem.equals(cleanPrefix + ";") || elem.startsWith(cleanPrefix + "$");
    }

    private static boolean isWideRegA(Opcode op) {
        if (op == null) return false;
        switch (op) {
            case MOVE_WIDE:
            case MOVE_WIDE_FROM16:
            case MOVE_WIDE_16:
            case MOVE_RESULT_WIDE:
            case RETURN_WIDE:
            case CONST_WIDE_16:
            case CONST_WIDE_32:
            case CONST_WIDE:
            case CONST_WIDE_HIGH16:
            case AGET_WIDE:
            case APUT_WIDE:
            case IGET_WIDE:
            case IPUT_WIDE:
            case SGET_WIDE:
            case SPUT_WIDE:
            case NEG_LONG:
            case NOT_LONG:
            case NEG_DOUBLE:
            case INT_TO_LONG:
            case INT_TO_DOUBLE:
            case FLOAT_TO_LONG:
            case FLOAT_TO_DOUBLE:
            case LONG_TO_DOUBLE:
            case DOUBLE_TO_LONG:
            case ADD_LONG:
            case SUB_LONG:
            case MUL_LONG:
            case DIV_LONG:
            case REM_LONG:
            case AND_LONG:
            case OR_LONG:
            case XOR_LONG:
            case SHL_LONG:
            case SHR_LONG:
            case USHR_LONG:
            case ADD_DOUBLE:
            case SUB_DOUBLE:
            case MUL_DOUBLE:
            case DIV_DOUBLE:
            case REM_DOUBLE:
            case ADD_LONG_2ADDR:
            case SUB_LONG_2ADDR:
            case MUL_LONG_2ADDR:
            case DIV_LONG_2ADDR:
            case REM_LONG_2ADDR:
            case AND_LONG_2ADDR:
            case OR_LONG_2ADDR:
            case XOR_LONG_2ADDR:
            case SHL_LONG_2ADDR:
            case SHR_LONG_2ADDR:
            case USHR_LONG_2ADDR:
            case ADD_DOUBLE_2ADDR:
            case SUB_DOUBLE_2ADDR:
            case MUL_DOUBLE_2ADDR:
            case DIV_DOUBLE_2ADDR:
            case REM_DOUBLE_2ADDR:
                return true;
            default:
                return false;
        }
    }

    private static boolean isWideRegB(Opcode op) {
        if (op == null) return false;
        switch (op) {
            case MOVE_WIDE:
            case MOVE_WIDE_FROM16:
            case MOVE_WIDE_16:
            case CMPL_DOUBLE:
            case CMPG_DOUBLE:
            case CMP_LONG:
            case NEG_LONG:
            case NOT_LONG:
            case NEG_DOUBLE:
            case LONG_TO_INT:
            case LONG_TO_FLOAT:
            case LONG_TO_DOUBLE:
            case DOUBLE_TO_INT:
            case DOUBLE_TO_FLOAT:
            case DOUBLE_TO_LONG:
            case ADD_LONG:
            case SUB_LONG:
            case MUL_LONG:
            case DIV_LONG:
            case REM_LONG:
            case AND_LONG:
            case OR_LONG:
            case XOR_LONG:
            case SHL_LONG:
            case SHR_LONG:
            case USHR_LONG:
            case ADD_DOUBLE:
            case SUB_DOUBLE:
            case MUL_DOUBLE:
            case DIV_DOUBLE:
            case REM_DOUBLE:
            case ADD_LONG_2ADDR:
            case SUB_LONG_2ADDR:
            case MUL_LONG_2ADDR:
            case DIV_LONG_2ADDR:
            case REM_LONG_2ADDR:
            case AND_LONG_2ADDR:
            case OR_LONG_2ADDR:
            case XOR_LONG_2ADDR:
            case ADD_DOUBLE_2ADDR:
            case SUB_DOUBLE_2ADDR:
            case MUL_DOUBLE_2ADDR:
            case DIV_DOUBLE_2ADDR:
            case REM_DOUBLE_2ADDR:
                return true;
            default:
                return false;
        }
    }

    private static boolean isWideRegC(Opcode op) {
        if (op == null) return false;
        switch (op) {
            case CMPL_DOUBLE:
            case CMPG_DOUBLE:
            case CMP_LONG:
            case ADD_LONG:
            case SUB_LONG:
            case MUL_LONG:
            case DIV_LONG:
            case REM_LONG:
            case AND_LONG:
            case OR_LONG:
            case XOR_LONG:
            case ADD_DOUBLE:
            case SUB_DOUBLE:
            case MUL_DOUBLE:
            case DIV_DOUBLE:
            case REM_DOUBLE:
                return true;
            default:
                return false;
        }
    }
}
