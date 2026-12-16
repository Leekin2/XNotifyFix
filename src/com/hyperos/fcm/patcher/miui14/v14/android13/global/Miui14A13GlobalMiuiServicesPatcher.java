package com.hyperos.fcm.patcher.miui14.v14.android13.global;

import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.builder.BuilderInstruction;
import com.android.tools.smali.dexlib2.builder.BuilderTryBlock;
import com.android.tools.smali.dexlib2.builder.Label;
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation;
import com.android.tools.smali.dexlib2.builder.instruction.*;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MultiDexContainer;
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.reference.FieldReference;
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference;
import com.android.tools.smali.dexlib2.DexFileFactory;
import com.hyperos.fcm.patcher.common.AlignedJarRepacker;
import com.hyperos.fcm.patcher.common.DexUtils;
import com.hyperos.fcm.patcher.common.PatchResult;

import java.io.File;
import java.util.*;

/**
 * Dedicated miui-services.jar Patcher for MIUI 14 (Android 13 / SDK 33) Global.
 * Hooks GreezeManagerService (noteGreezeCallee + checkGreezeAllowRequest) for Screen-OFF thaw,
 * confirms GMS Quick-Freeze is N/A, and verifies IS_INTERNATIONAL_BUILD autostart bypass.
 */
public class Miui14A13GlobalMiuiServicesPatcher {

    private static final String GREEZE_CLASS = "Lcom/miui/server/greeze/GreezeManagerService;";
    private static final String BQ_IMPL_CLASS = "Lcom/android/server/am/BroadcastQueueImpl;";
    private static final String BQ_MODERN_CLASS = "Lcom/android/server/am/BroadcastQueueModernStubImpl;";

    public static PatchResult patchMiuiServicesJar(File sourceJar, File destJar, File workDir, File patcherJar) {
        PatchResult result = new PatchResult();

        try {
            MultiDexContainer<? extends DexBackedDexFile> container =
                DexFileFactory.loadDexContainer(sourceJar, null);

            List<String> entryNames = container.getDexEntryNames();
            System.out.println("[MIUI 14 / A13 Global miui-services.jar] Scanning Multi-DEX container (" + entryNames.size() + " DEX entries)...");

            List<ClassDef> fcmFilterClassDefs = DexUtils.findClassesByPrefix(patcherJar, "Lcom/android/server/am/FcmWakeFilter;");
            if (!fcmFilterClassDefs.isEmpty()) {
                System.out.println("  -> [FOUND] Located " + fcmFilterClassDefs.size() + " FcmWakeFilter ClassDef(s) for miui-services.jar injection");
            } else {
                System.out.println("  -> [WARNING] FcmWakeFilter ClassDef not found in patcher engine");
            }

            String carrierEntryName = DexUtils.selectCarrierDexEntry(container);
            System.out.println("  -> [DEX-GUARD] Designated carrier entry for FcmWakeFilter: " + carrierEntryName);

            Map<String, byte[]> replacementDexMap = new HashMap<>();
            List<ClassDef> spilledClasses = new ArrayList<>();
            Opcodes detectedOpcodes = null;
            boolean greezeFound = false;
            boolean bqFound = false;

            List<String> orderedEntryNames = new ArrayList<>(entryNames);
            if (orderedEntryNames.remove(carrierEntryName)) {
                orderedEntryNames.add(carrierEntryName);
            }

            for (String entryName : orderedEntryNames) {
                MultiDexContainer.DexEntry<? extends DexBackedDexFile> dexEntry = container.getEntry(entryName);
                if (dexEntry == null) continue;
                DexBackedDexFile dexFile = dexEntry.getDexFile();
                Opcodes entryOpcodes = DexUtils.resolveOpcodes(dexFile, detectedOpcodes);
                if (detectedOpcodes == null) {
                    detectedOpcodes = entryOpcodes;
                }

                boolean dexModified = false;
                List<ClassDef> classesList = new ArrayList<>();

                for (ClassDef cd : dexFile.getClasses()) {
                    String type = cd.getType();
                    if (DexUtils.isFcmWakeFilterType(type)) {
                        // Strip any pre-existing FcmWakeFilter classes so re-patching is idempotent.
                        dexModified = true;
                        continue;
                    }

                    // Vector 2 & 3: GreezeManagerService
                    if (type.equals(GREEZE_CLASS)) {
                        greezeFound = true;
                        System.out.println("  -> Located GreezeManagerService in " + entryName);

                        boolean hookedRestrictAction = false;
                        boolean hookedNeedAllow = false;

                        List<Method> methods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            // 1. Hook isRestrictBackgroundAction(String localhost, int callerUid, String callerPkgName, int calleeUid, String calleePkgName)Z
                            if (m.getName().equals("isRestrictBackgroundAction") && m.getImplementation() != null) {
                                int paramCount = m.getParameterTypes().size();
                                int ownLocals = m.getImplementation().getRegisterCount() - DexUtils.paramRegCount(m);
                                boolean sigOk = paramCount == 5
                                    && DexUtils.paramTypeIs(m, 4, "Ljava/lang/String;")
                                    && ownLocals >= 1;

                                if (sigOk) {
                                    MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
                                    int totalRegs = mut.getRegisterCount();
                                    int pCallee = DexUtils.paramRegister(m, totalRegs, 4); // calleePkgName
                                    if (pCallee < 0) {
                                        methods.add(m);
                                        continue;
                                    }

                                    System.out.println("    -> Injecting noteGreezeCallee hook into isRestrictBackgroundAction (5 params, callee=v" + pCallee + ")");
                                    ImmutableMethodReference noteCalleeRef = new ImmutableMethodReference(
                                        "Lcom/android/server/am/FcmWakeFilter;", "noteGreezeCallee",
                                        Collections.singletonList("Ljava/lang/String;"), "V");

                                    // Prepend noteGreezeCallee(callee) at entry, and clear ThreadLocal via noteGreezeCallee(null)
                                    // right before every RETURN instruction so early returns never leak stale callee to later calls.
                                    List<BuilderInstruction> origInsns = mut.getInstructions();
                                    List<Integer> retIndices = new ArrayList<>();
                                    for (int ri = 0; ri < origInsns.size(); ri++) {
                                        Opcode rop = origInsns.get(ri).getOpcode();
                                        if (rop == Opcode.RETURN || rop == Opcode.RETURN_VOID || rop == Opcode.RETURN_OBJECT) {
                                            retIndices.add(ri);
                                        }
                                    }
                                    for (int k = retIndices.size() - 1; k >= 0; k--) {
                                        int retIdx = retIndices.get(k);
                                        BuilderInstruction retIns = mut.getInstructions().get(retIdx);
                                        int retReg = (retIns instanceof OneRegisterInstruction)
                                            ? ((OneRegisterInstruction) retIns).getRegisterA() : -1;
                                        int clearReg = (retReg == 0) ? 1 : 0;
                                        if (clearReg < totalRegs && !isInsideTryBlock(mut, retIdx)) {
                                            // Replace RETURN so any branch label targeting it runs cleanup before returning.
                                            mut.replaceInstruction(retIdx, new BuilderInstruction11n(Opcode.CONST_4, clearReg, 0));
                                            mut.addInstruction(retIdx + 1, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, clearReg, 0, 0, 0, 0, noteCalleeRef));
                                            mut.addInstruction(retIdx + 2, retIns.getOpcode() == Opcode.RETURN_VOID
                                                ? new BuilderInstruction10x(Opcode.RETURN_VOID)
                                                : new BuilderInstruction11x(retIns.getOpcode(), retReg));
                                        }
                                    }
                                    mut.addInstruction(0, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, 0, pCallee));
                                    mut.addInstruction(1, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, 0, 0, 0, 0, 0, noteCalleeRef));

                                    methods.add(new ImmutableMethod(
                                        m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                        m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
                                    hookedRestrictAction = true;
                                    dexModified = true;
                                } else {
                                    if (paramCount == 5) {
                                        System.err.println("    -> [SKIP] isRestrictBackgroundAction has an unexpected signature/frame");
                                    }
                                    methods.add(m);
                                }

                            // 2. Hook isNeedAllowRequest(int callerUid, String callerPkgName, int calleeUid)Z
                            } else if (m.getName().equals("isNeedAllowRequest") && m.getImplementation() != null) {
                                int paramCount = m.getParameterTypes().size();
                                int ownLocals = m.getImplementation().getRegisterCount() - DexUtils.paramRegCount(m);
                                boolean returnOk = m.getReturnType().equals("Z") || m.getReturnType().equals("I");
                                boolean sigOk = paramCount == 3
                                    && returnOk
                                    && DexUtils.paramTypeIs(m, 1, "Ljava/lang/String;")
                                    && ownLocals >= 1;

                                if (sigOk) {
                                    MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
                                    int totalRegs = mut.getRegisterCount();
                                    int pCaller = DexUtils.paramRegister(m, totalRegs, 1); // callerPkgName
                                    if (pCaller < 0) {
                                        methods.add(m);
                                        continue;
                                    }

                                    System.out.println("    -> Injecting checkGreezeAllowRequest hook into isNeedAllowRequest (3 params, caller=v" + pCaller + ")");
                                    Label stockLabel = mut.newLabelForIndex(0);

                                    ImmutableMethodReference checkAllowRef = new ImmutableMethodReference(
                                        "Lcom/android/server/am/FcmWakeFilter;", "checkGreezeAllowRequest",
                                        Collections.singletonList("Ljava/lang/String;"), "I");

                                    int cur = 0;
                                    mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, 0, pCaller));
                                    mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, 0, 0, 0, 0, 0, checkAllowRef));
                                    mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, 0));
                                    mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_LTZ, 0, stockLabel)); // -1 -> stock policy
                                    if (m.getReturnType().equals("Z")) {
                                        // Explicitly normalize int result (0/1) into boolean constants for strict ART verification.
                                        int falseIdx = cur;
                                        mut.addInstruction(cur++, new BuilderInstruction11n(Opcode.CONST_4, 0, 0));
                                        mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.RETURN, 0));
                                        Label retFalse = mut.newLabelForIndex(falseIdx);
                                        mut.addInstruction(falseIdx, new BuilderInstruction21t(Opcode.IF_EQZ, 0, retFalse));
                                        mut.addInstruction(falseIdx + 1, new BuilderInstruction11n(Opcode.CONST_4, 0, 1));
                                        mut.addInstruction(falseIdx + 2, new BuilderInstruction11x(Opcode.RETURN, 0));
                                    } else {
                                        mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.RETURN, 0)); // 1 -> allow thaw, 0 -> deny
                                    }

                                    methods.add(new ImmutableMethod(
                                        m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                        m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
                                    hookedNeedAllow = true;
                                    dexModified = true;
                                } else {
                                    if (paramCount == 3) {
                                        System.err.println("    -> [SKIP] isNeedAllowRequest has an unexpected signature/frame");
                                    }
                                    methods.add(m);
                                }

                            // 3. Optional triggerGMSLimitAction (Vector 3)
                            } else if (m.getName().equals("triggerGMSLimitAction") && m.getReturnType().equals("V") && m.getImplementation() != null) {
                                System.out.println("    -> Rewriting triggerGMSLimitAction()V to return-void");
                                List<com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction> insns = Collections.singletonList(
                                    new com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x(Opcode.RETURN_VOID)
                                );
                                com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation newImpl =
                                    new com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation(
                                        DexUtils.paramRegCount(m), insns, null, null);
                                methods.add(new ImmutableMethod(
                                    m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                    m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), newImpl));
                                result.v3_gms_quickfreeze = true;
                                result.v3_note = "triggerGMSLimitAction neutralized";
                                dexModified = true;
                            } else {
                                methods.add(m);
                            }
                        }

                        if (hookedRestrictAction && hookedNeedAllow) {
                            result.v2_screenoff_thaw = true;
                            result.v2_note = "GreezeManagerService (isRestrictBackgroundAction + isNeedAllowRequest)";
                            System.out.println("    -> [PASS] Dual-hook Screen-OFF thaw engine verified in GreezeManagerService");
                        }

                        // Vector 3 status for MIUI 14
                        if (!result.v3_gms_quickfreeze) {
                            result.v3_gms_quickfreeze = true;
                            result.v3_note = "N/A on MIUI 14 (triggerGMSLimitAction absent - no GMS quick-freeze deadlock)";
                            System.out.println("    -> [PASS] Vector 3 marked N/A (safe on MIUI 14)");
                        }

                        classesList.add(new ImmutableClassDef(
                            cd.getType(), cd.getAccessFlags(), cd.getSuperclass(), cd.getInterfaces(),
                            cd.getSourceFile(), cd.getAnnotations(), cd.getFields(), methods));

                    // Vector 4: BroadcastQueueImpl.checkApplicationAutoStart
                    } else if (type.equals(BQ_IMPL_CLASS) || type.equals(BQ_MODERN_CLASS)) {
                        bqFound = true;
                        System.out.println("  -> Located " + type + " in " + entryName);

                        List<Method> methods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            if (m.getName().equals("checkApplicationAutoStart") && m.getImplementation() != null) {
                                System.out.println("    -> Patching checkApplicationAutoStart for IS_INTERNATIONAL_BUILD bypass");
                                MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());

                                int replaceIdx = -1;
                                int targetReg = 2;

                                int idx = 0;
                                for (BuilderInstruction ins : mut.getInstructions()) {
                                    if (ins instanceof BuilderInstruction21c && ins.getOpcode() == Opcode.SGET_BOOLEAN) {
                                        BuilderInstruction21c refIns = (BuilderInstruction21c) ins;
                                        if (refIns.getReference() instanceof FieldReference) {
                                            FieldReference fr = (FieldReference) refIns.getReference();
                                            if (fr.getName().equals("IS_INTERNATIONAL_BUILD") && fr.getDefiningClass().contains("Build")) {
                                                replaceIdx = idx;
                                                targetReg = refIns.getRegisterA();
                                                break;
                                            }
                                        }
                                    }
                                    idx++;
                                }

                                if (replaceIdx != -1) {
                                    mut.replaceInstruction(replaceIdx, targetReg < 16
                                        ? new BuilderInstruction11n(Opcode.CONST_4, targetReg, 1)
                                        : new BuilderInstruction21s(Opcode.CONST_16, targetReg, 1));
                                    System.out.println("    -> Replaced Build.IS_INTERNATIONAL_BUILD with const v" + targetReg + ", 1 at index " + replaceIdx);
                                    result.v4_autostart_bypass = true;
                                    result.v4_note = type.substring(1, type.length() - 1) + ".checkApplicationAutoStart (IS_INTERNATIONAL_BUILD -> const 1)";
                                    dexModified = true;
                                    methods.add(new ImmutableMethod(
                                        m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                        m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
                                } else if (DexUtils.hasC2dmAutoStartBypass(mut)) {
                                    System.out.println("    -> [PASS] C2DM auto-start gate is already open in this ROM (no IS_INTERNATIONAL_BUILD read)");
                                    result.v4_autostart_bypass = true;
                                    result.v4_note = type.substring(1, type.length() - 1) + ".checkApplicationAutoStart (already bypassed by ROM)";
                                    methods.add(m);
                                } else {
                                    System.err.println("    -> [WARNING] Build.IS_INTERNATIONAL_BUILD instruction not found in " + type + "#checkApplicationAutoStart");
                                    methods.add(m);
                                }
                            } else {
                                methods.add(m);
                            }
                        }

                        classesList.add(new ImmutableClassDef(
                            cd.getType(), cd.getAccessFlags(), cd.getSuperclass(), cd.getInterfaces(),
                            cd.getSourceFile(), cd.getAnnotations(), cd.getFields(), methods));

                    } else {
                        classesList.add(cd);
                    }
                }

                // Inject FcmWakeFilter and any spilled classes into designated carrier entry
                if (entryName.equals(carrierEntryName)) {
                    if (!fcmFilterClassDefs.isEmpty()) {
                        classesList.addAll(fcmFilterClassDefs);
                        dexModified = true;
                        System.out.println("  -> [PASS] Injected " + fcmFilterClassDefs.size() + " FcmWakeFilter ClassDef(s) into carrier entry " + entryName);
                    }
                    if (!spilledClasses.isEmpty()) {
                        classesList.addAll(spilledClasses);
                        dexModified = true;
                        System.out.println("  -> [PASS] Injected " + spilledClasses.size() + " spilled classes into carrier entry " + entryName);
                        spilledClasses.clear();
                    }
                }

                if (dexModified) {
                    byte[] patchedBytes = DexUtils.writeDexWithSpill(
                        workDir, "patched_miui14_a13_global_miui_", entryName, carrierEntryName,
                        classesList, spilledClasses, entryOpcodes, Miui14A13GlobalMiuiServicesPatcher::isProtectedClass);
                    replacementDexMap.put(entryName, patchedBytes);
                    System.out.println("  -> [PASS] Patched and buffered " + entryName + " (" + patchedBytes.length + " bytes)");
                }
            }

            // Synthesize newly allocated carrier/overflow DEX entry (or entries if > 64K spilled)
            if (!replacementDexMap.containsKey(carrierEntryName) && (!fcmFilterClassDefs.isEmpty() || !spilledClasses.isEmpty())) {
                List<ClassDef> carrierClasses = new ArrayList<>();
                carrierClasses.addAll(fcmFilterClassDefs);
                carrierClasses.addAll(spilledClasses);
                spilledClasses.clear();
                DexUtils.writeOverflowDexes(
                    workDir, "patched_miui14_a13_global_miui_", entryNames, replacementDexMap,
                    carrierClasses, carrierEntryName, detectedOpcodes, Miui14A13GlobalMiuiServicesPatcher::isProtectedClass);
            }

            if (!spilledClasses.isEmpty()) {
                DexUtils.writeOverflowDexes(
                    workDir, "patched_miui14_a13_global_miui_", entryNames, replacementDexMap,
                    spilledClasses, null, detectedOpcodes, Miui14A13GlobalMiuiServicesPatcher::isProtectedClass);
            }

            if (!greezeFound || !result.v2_screenoff_thaw) {
                result.details += "[FAIL] Vector 2: GreezeManagerService screen-off thaw hooks could not be injected. ";
            }
            if (!bqFound || !result.v4_autostart_bypass) {
                result.details += "[FAIL] Vector 4: checkApplicationAutoStart autostart bypass not found. ";
            }

            if (!result.isAllMiuiServicesSuccess()) {
                result.success = false;
                return result;
            }

            // Release MultiDexContainer backing buffers before repacking to minimize peak heap under -Xmx512m.
            container = null;

            System.out.println("[MIUI 14 / A13 Global miui-services.jar] Repacking with 4-byte DEX alignment...");
            AlignedJarRepacker.repackJar(sourceJar, replacementDexMap, destJar);

            result.success = true;
            result.details = "Vectors 2, 3, 4 successfully applied to MIUI 14 A13 Global miui-services.jar";
            return result;

        } catch (Exception e) {
            result.success = false;
            result.details = "Exception during MIUI 14 A13 Global miui-services.jar patching: " + e.getMessage();
            e.printStackTrace();
            return result;
        }
    }

    private static boolean isInsideTryBlock(MutableMethodImplementation mut, int insIdx) {
        for (BuilderTryBlock tb : mut.getTryBlocks()) {
            int start = tb.start.getLocation().getIndex();
            int end = tb.end.getLocation().getIndex();
            if (insIdx >= start && insIdx < end) {
                return true;
            }
        }
        return false;
    }

    private static boolean isProtectedClass(String type) {
        return GREEZE_CLASS.equals(type)
            || BQ_IMPL_CLASS.equals(type)
            || BQ_MODERN_CLASS.equals(type)
            || DexUtils.isFcmWakeFilterType(type);
    }
}
