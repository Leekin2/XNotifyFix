package com.hyperos.fcm.patcher.common;

import com.android.tools.smali.dexlib2.DexFileFactory;
import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.ExceptionHandler;
import com.android.tools.smali.dexlib2.iface.Field;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MultiDexContainer;
import com.android.tools.smali.dexlib2.iface.TryBlock;
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.Instruction;
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.ThreeRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.reference.FieldReference;
import com.android.tools.smali.dexlib2.iface.reference.MethodReference;
import com.android.tools.smali.dexlib2.iface.reference.Reference;
import com.android.tools.smali.dexlib2.iface.reference.TypeReference;

import java.io.File;
import java.util.*;

/**
 * Validates structural integrity, register safety, and referential linkage across repacked Multi-DEX archives.
 * Catches:
 * 1. Dangling class, method, or field references (prevents NoClassDefFoundError / NoSuchMethodError).
 * 2. Multi-DEX duplicate class definition collisions (prevents ClassFormatError).
 * 3. Dalvik register index violations and format overruns (prevents ART VerifyError).
 * 4. Dalvik 64K table section overflows (prevents dex header parse aborts).
 */
public class LinkageVerifier {

    public static boolean verifyJarLinkage(File jarFile, String targetPrefix) {
        return verifyJarLinkage(jarFile, targetPrefix, null);
    }

    /**
     * Same as {@link #verifyJarLinkage(File, String)}, but duplicate class definitions that
     * already exist in {@code originalJar} are tolerated. Ported ROMs often ship framework jars
     * where a class is defined in two DEX entries (ART loads the first one); the patcher did not
     * create those, so they must not abort the install.
     */
    public static boolean verifyJarLinkage(File jarFile, String targetPrefix, File originalJar) {
        if (jarFile == null || !jarFile.exists()) {
            System.err.println("[LinkageVerifier] Error: Target JAR does not exist: " + jarFile);
            return false;
        }

        try {
            MultiDexContainer<? extends DexBackedDexFile> container =
                DexFileFactory.loadDexContainer(jarFile, null);

            Set<String> definedClasses = new HashSet<>();
            Set<String> definedMethods = new HashSet<>();
            Set<String> definedFields = new HashSet<>();
            Map<String, String> classToDexMap = new HashMap<>();
            List<String> violations = new ArrayList<>();
            Set<String> stockDuplicates = collectDuplicateClasses(originalJar);
            if (!stockDuplicates.isEmpty()) {
                System.out.println("  -> [INFO] " + stockDuplicates.size()
                    + " duplicate class definition(s) already present in stock " + jarFile.getName() + " (ignored)");
            }

            // Phase 1: Structural cataloging, Duplicate ClassDef check, and 64K Table bounds
            for (String entryName : container.getDexEntryNames()) {
                MultiDexContainer.DexEntry<? extends DexBackedDexFile> entry = container.getEntry(entryName);
                if (entry == null) continue;
                DexBackedDexFile df = entry.getDexFile();

                // 64K Table Section Bounds Check
                int methodCount = df.getMethodSection().size();
                int fieldCount = df.getFieldSection().size();
                int typeCount = df.getTypeSection().size();
                int protoCount = df.getProtoSection().size();
                if (methodCount > 65535) {
                    violations.add("TABLE OVERFLOW in " + entryName + ": method section size ("
                        + methodCount + ") exceeds Dalvik 16-bit limit (65535)");
                }
                if (fieldCount > 65535) {
                    violations.add("TABLE OVERFLOW in " + entryName + ": field section size ("
                        + fieldCount + ") exceeds Dalvik 16-bit limit (65535)");
                }
                if (typeCount > 65535) {
                    violations.add("TABLE OVERFLOW in " + entryName + ": type section size ("
                        + typeCount + ") exceeds Dalvik 16-bit limit (65535)");
                }
                if (protoCount > 65535) {
                    violations.add("TABLE OVERFLOW in " + entryName + ": proto section size ("
                        + protoCount + ") exceeds Dalvik 16-bit limit (65535)");
                }

                for (ClassDef cd : df.getClasses()) {
                    String classType = cd.getType();
                    String prevDex = classToDexMap.put(classType, entryName);
                    if (prevDex != null && !prevDex.equals(entryName)
                            && (!stockDuplicates.contains(classType) || DexUtils.isFcmWakeFilterType(classType))) {
                        violations.add("DUPLICATE CLASS DEFINITION: " + classType
                            + " is defined in multiple DEX entries (" + prevDex + " and " + entryName + ")");
                    }

                    definedClasses.add(classType);

                    // Phase 3 only queries method/field definitions on targetPrefix classes (e.g. FcmWakeFilter*).
                    // Filtering here avoids retaining ~450K framework signature Strings (~150-180MB) on 40MB+ JARs.
                    if (matchesTarget(classType, targetPrefix)) {
                        for (Method m : cd.getMethods()) {
                            StringBuilder sb = new StringBuilder(classType).append("->").append(m.getName()).append("(");
                            for (CharSequence pt : m.getParameterTypes()) {
                                sb.append(pt.toString());
                            }
                            sb.append(")").append(m.getReturnType());
                            definedMethods.add(sb.toString());
                        }

                        for (Field f : cd.getFields()) {
                            definedFields.add(classType + "->" + f.getName() + ":" + f.getType());
                        }
                    }
                }
            }

            // Phase 2: Dalvik Register Bounds and ART Verifier Emulation
            for (String entryName : container.getDexEntryNames()) {
                MultiDexContainer.DexEntry<? extends DexBackedDexFile> entry = container.getEntry(entryName);
                if (entry == null) continue;
                DexBackedDexFile df = entry.getDexFile();

                for (ClassDef cd : df.getClasses()) {
                    for (Method m : cd.getMethods()) {
                        if (m.getImplementation() == null) continue;

                        int maxReg = m.getImplementation().getRegisterCount();
                        int insSize = DexUtils.paramRegCount(m);
                        if (insSize > maxReg) {
                            violations.add("REGISTER FRAME UNDERFLOW in " + cd.getType() + "->" + m.getName()
                                + ": ins_size (" + insSize + ") > registerCount (" + maxReg + ")");
                        }
                        int totalCodeUnits = 0;
                        for (Instruction ins : m.getImplementation().getInstructions()) {
                            totalCodeUnits += ins.getCodeUnits();
                            Opcode op = ins.getOpcode();
                            // Verify register operand bounds against allocated code item registerCount (including wide pairs)
                            if (ins instanceof OneRegisterInstruction) {
                                int rA = ((OneRegisterInstruction) ins).getRegisterA();
                                int topA = isWideRegA(op) ? (rA + 1) : rA;
                                if (topA >= maxReg) {
                                    violations.add("REGISTER OVERFLOW in " + cd.getType() + "->" + m.getName()
                                        + ": register v" + rA + (topA != rA ? "..v" + topA : "")
                                        + " >= registerCount (" + maxReg + ")");
                                }
                            }
                            if (ins instanceof TwoRegisterInstruction) {
                                int rB = ((TwoRegisterInstruction) ins).getRegisterB();
                                int topB = isWideRegB(op) ? (rB + 1) : rB;
                                if (topB >= maxReg) {
                                    violations.add("REGISTER OVERFLOW in " + cd.getType() + "->" + m.getName()
                                        + ": register v" + rB + (topB != rB ? "..v" + topB : "")
                                        + " >= registerCount (" + maxReg + ")");
                                }
                            }
                            if (ins instanceof ThreeRegisterInstruction) {
                                int rC = ((ThreeRegisterInstruction) ins).getRegisterC();
                                int topC = isWideRegC(op) ? (rC + 1) : rC;
                                if (topC >= maxReg) {
                                    violations.add("REGISTER OVERFLOW in " + cd.getType() + "->" + m.getName()
                                        + ": register v" + rC + (topC != rC ? "..v" + topC : "")
                                        + " >= registerCount (" + maxReg + ")");
                                }
                            }
                            if (ins instanceof FiveRegisterInstruction) {
                                FiveRegisterInstruction fri = (FiveRegisterInstruction) ins;
                                int rc = fri.getRegisterCount();
                                if (rc > 0 && fri.getRegisterC() >= maxReg) {
                                    violations.add("REGISTER OVERFLOW in " + cd.getType() + "->" + m.getName()
                                        + ": registerC v" + fri.getRegisterC() + " >= " + maxReg);
                                }
                                if (rc > 1 && fri.getRegisterD() >= maxReg) {
                                    violations.add("REGISTER OVERFLOW in " + cd.getType() + "->" + m.getName()
                                        + ": registerD v" + fri.getRegisterD() + " >= " + maxReg);
                                }
                                if (rc > 2 && fri.getRegisterE() >= maxReg) {
                                    violations.add("REGISTER OVERFLOW in " + cd.getType() + "->" + m.getName()
                                        + ": registerE v" + fri.getRegisterE() + " >= " + maxReg);
                                }
                                if (rc > 3 && fri.getRegisterF() >= maxReg) {
                                    violations.add("REGISTER OVERFLOW in " + cd.getType() + "->" + m.getName()
                                        + ": registerF v" + fri.getRegisterF() + " >= " + maxReg);
                                }
                                if (rc > 4 && fri.getRegisterG() >= maxReg) {
                                    violations.add("REGISTER OVERFLOW in " + cd.getType() + "->" + m.getName()
                                        + ": registerG v" + fri.getRegisterG() + " >= " + maxReg);
                                }
                            }
                            if (ins instanceof RegisterRangeInstruction) {
                                RegisterRangeInstruction rri = (RegisterRangeInstruction) ins;
                                int start = rri.getStartRegister();
                                int count = rri.getRegisterCount();
                                if (count > 0 && (start + count) > maxReg) {
                                    violations.add("RANGE OVERFLOW in " + cd.getType() + "->" + m.getName()
                                        + ": v" + start + "..v" + (start + count - 1) + " exceeds registerCount (" + maxReg + ")");
                                }
                            }

                            // Phase 3: Inspect all instructions referencing targetPrefix (Linkage)
                            if (ins instanceof ReferenceInstruction) {
                                Reference ref = ((ReferenceInstruction) ins).getReference();

                                if (ref instanceof TypeReference) {
                                    String type = ((TypeReference) ref).getType();
                                    if (matchesTarget(type, targetPrefix) && !definedClasses.contains(type)) {
                                        violations.add("Method " + cd.getType() + "->" + m.getName()
                                            + " references MISSING CLASS: " + type);
                                    }
                                } else if (ref instanceof MethodReference) {
                                    MethodReference mr = (MethodReference) ref;
                                    String defClass = mr.getDefiningClass();
                                    if (matchesTarget(defClass, targetPrefix)) {
                                        if (!definedClasses.contains(defClass)) {
                                            violations.add("Method " + cd.getType() + "->" + m.getName()
                                                + " references method on MISSING CLASS: " + defClass);
                                        } else {
                                            StringBuilder sb = new StringBuilder(defClass).append("->").append(mr.getName()).append("(");
                                            for (CharSequence pt : mr.getParameterTypes()) {
                                                sb.append(pt.toString());
                                            }
                                            sb.append(")").append(mr.getReturnType());
                                            if (!definedMethods.contains(sb.toString())) {
                                                violations.add("Method " + cd.getType() + "->" + m.getName()
                                                    + " references UNDEFINED METHOD: " + sb.toString());
                                            }
                                        }
                                    }
                                } else if (ref instanceof FieldReference) {
                                    FieldReference fr = (FieldReference) ref;
                                    String defClass = fr.getDefiningClass();
                                    if (matchesTarget(defClass, targetPrefix)) {
                                        if (!definedClasses.contains(defClass)) {
                                            violations.add("Method " + cd.getType() + "->" + m.getName()
                                                + " references field on MISSING CLASS: " + defClass);
                                        } else {
                                            String fieldSig = defClass + "->" + fr.getName() + ":" + fr.getType();
                                            if (!definedFields.contains(fieldSig)) {
                                                violations.add("Method " + cd.getType() + "->" + m.getName()
                                                    + " references UNDEFINED FIELD: " + fieldSig);
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Verify TryBlock & ExceptionHandler code-unit bounds so malformed try ranges never reach ART
                        for (TryBlock<? extends ExceptionHandler> tb : m.getImplementation().getTryBlocks()) {
                            int tbStart = tb.getStartCodeAddress();
                            int tbLen = tb.getCodeUnitCount();
                            if (tbStart < 0 || tbLen <= 0 || tbStart + tbLen > totalCodeUnits) {
                                violations.add("INVALID TRY BLOCK in " + cd.getType() + "->" + m.getName()
                                    + ": range [" + tbStart + ", " + (tbStart + tbLen) + ") outside code size " + totalCodeUnits);
                            }
                            for (ExceptionHandler eh : tb.getExceptionHandlers()) {
                                int handlerAddr = eh.getHandlerCodeAddress();
                                if (handlerAddr < 0 || handlerAddr >= totalCodeUnits) {
                                    violations.add("INVALID CATCH HANDLER in " + cd.getType() + "->" + m.getName()
                                        + ": handler @" + handlerAddr + " outside code size " + totalCodeUnits);
                                }
                            }
                        }
                    }
                }
            }

            if (!violations.isEmpty()) {
                System.err.println("=================================================");
                System.err.println("[!] FATAL LINKAGE & INTEGRITY CHECK FAILED: " + jarFile.getName());
                System.err.println("    " + violations.size() + " critical bytecode/structural violation(s) detected!");
                for (String v : violations) {
                    System.err.println("    -> " + v);
                }
                System.err.println("=================================================");
                return false;
            }

            System.out.println("  -> [PASS] Bytecode linkage & structural integrity verified for " + jarFile.getName());
            return true;

        } catch (Exception e) {
            System.err.println("[LinkageVerifier] Exception during linkage verification: " + e.getMessage());
            e.printStackTrace();
            return false;
        }
    }

    /** Classes defined in more than one DEX entry of {@code jarFile}; empty when it cannot be read. */
    private static Set<String> collectDuplicateClasses(File jarFile) {
        Set<String> duplicates = new HashSet<>();
        if (jarFile == null || !jarFile.exists()) return duplicates;
        try {
            MultiDexContainer<? extends DexBackedDexFile> container =
                DexFileFactory.loadDexContainer(jarFile, null);
            Map<String, String> seen = new HashMap<>();
            for (String entryName : container.getDexEntryNames()) {
                MultiDexContainer.DexEntry<? extends DexBackedDexFile> entry = container.getEntry(entryName);
                if (entry == null) continue;
                for (ClassDef cd : entry.getDexFile().getClasses()) {
                    String prev = seen.put(cd.getType(), entryName);
                    if (prev != null && !prev.equals(entryName)) duplicates.add(cd.getType());
                }
            }
        } catch (Exception e) {
            System.err.println("[LinkageVerifier] Warning: could not read stock jar " + jarFile + ": " + e.getMessage());
        }
        return duplicates;
    }

    private static boolean matchesTarget(String type, String targetPrefix) {
        if (type == null || targetPrefix == null) return false;
        String cleanPrefix = targetPrefix.endsWith(";") ? targetPrefix.substring(0, targetPrefix.length() - 1) : targetPrefix;
        return type.equals(cleanPrefix + ";") || type.startsWith(cleanPrefix + "$");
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
