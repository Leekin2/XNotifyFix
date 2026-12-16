package com.hyperos.fcm.patcher.hyperos.os3.android16.cn;

import com.android.tools.smali.dexlib2.AccessFlags;
import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.builder.BuilderInstruction;
import com.android.tools.smali.dexlib2.builder.Label;
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation;
import com.android.tools.smali.dexlib2.builder.instruction.*;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Field;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MultiDexContainer;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.reference.FieldReference;
import com.android.tools.smali.dexlib2.iface.reference.Reference;
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation;
import com.android.tools.smali.dexlib2.immutable.instruction.*;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableFieldReference;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference;
import com.android.tools.smali.dexlib2.DexFileFactory;
import com.hyperos.fcm.patcher.common.AlignedJarRepacker;
import com.hyperos.fcm.patcher.common.DexUtils;
import com.hyperos.fcm.patcher.common.PatchResult;

import java.io.File;
import java.util.*;

/**
 * Dedicated miui-services.jar Patcher for Xiaomi HyperOS 3.0 (Android 16 / SDK 36) China.
 * Preserves the exact, verified DomesticPolicy, GMS QuickFreeze, and ModernStub bytecode modifications.
 */
public class Hyperos3A16CnMiuiServicesPatcher {

    public static PatchResult patchMiuiServicesJar(File sourceJar, File destJar, File workDir, File patcherJar) {
        PatchResult result = new PatchResult();

        try {
            MultiDexContainer<? extends DexBackedDexFile> container =
                DexFileFactory.loadDexContainer(sourceJar, null);

            List<String> entryNames = container.getDexEntryNames();
            System.out.println("[HyperOS 3.0 / A16 CN miui-services.jar] Scanning Multi-DEX container (" + entryNames.size() + " DEX entries)...");

            List<ClassDef> fcmFilterClassDefs = DexUtils.findClassesByPrefix(patcherJar, "Lcom/android/server/am/FcmWakeFilter;");
            if (!fcmFilterClassDefs.isEmpty()) {
                System.out.println("  -> [FOUND] Located " + fcmFilterClassDefs.size() + " FcmWakeFilter ClassDef(s) for miui-services.jar injection");
            }

            String carrierEntryName = DexUtils.selectCarrierDexEntry(container);
            System.out.println("  -> [DEX-GUARD] Designated carrier entry for FcmWakeFilter: " + carrierEntryName);

            Map<String, byte[]> replacementDexMap = new HashMap<>();
            List<ClassDef> spilledClasses = new ArrayList<>();
            Opcodes detectedOpcodes = null;
            int greezeOccurrences = 0;
            int firstGreezeDexIdx = Integer.MAX_VALUE;
            boolean firstGreezeV2 = false;
            boolean firstGreezeV3 = false;
            int bqOccurrences = 0;
            int firstBqDexIdx = Integer.MAX_VALUE;
            boolean firstBqV4 = false;
            boolean sawFoldCandidate = false;

            // Ensure carrierEntryName is processed last among existing DEX entries so that any
            // classes spilled from earlier entries are ready to be injected into carrierEntryName.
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

                    // Vector 2 & 3: GreezeManagerService (Vector 2: Screen-OFF C2DM Thaw, Vector 3: GMS Quick-Freeze Neutralizer)
                    if (type.equals("Lcom/miui/server/greeze/GreezeManagerService;")) {
                        greezeOccurrences++;
                        int curDexIdx = DexUtils.parseDexIndex(entryName);
                        if (greezeOccurrences > 1) {
                            System.out.println("  -> [WARNING] Duplicate GreezeManagerService found in " + entryName
                                + " (ported ROM shadowing risk; ART loads lowest-index DEX first)");
                        } else {
                            System.out.println("  -> Located GreezeManagerService in " + entryName);
                        }
                        boolean classV2 = false;
                        boolean classV3 = false;
                        List<Method> methods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            if (m.getName().equals("triggerGMSLimitAction") && m.getReturnType().equals("V") && m.getImplementation() != null) {
                                // The signature is not stable across HyperOS 3 CN builds:
                                //   OS2.x / early OS3 : triggerGMSLimitAction()V
                                //   OS3.0.307.0 (MIX Fold 4, 24072PX77C) : triggerGMSLimitAction(Z)V
                                // Match on name + void return only, and size the stub frame from the
                                // real signature (registers_size must be >= ins_size, or ART rejects it).
                                int stubRegs = DexUtils.paramRegCount(m);
                                System.out.println("    -> Rewriting triggerGMSLimitAction("
                                    + String.join("", m.getParameterTypes()) + ")V to return-void (GMS unfreeze, "
                                    + stubRegs + " regs)");
                                List<com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction> insns = Collections.singletonList(
                                    new ImmutableInstruction10x(Opcode.RETURN_VOID)
                                );
                                ImmutableMethodImplementation newImpl = new ImmutableMethodImplementation(stubRegs, insns, null, null);
                                methods.add(new ImmutableMethod(
                                    m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                    m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), newImpl));
                                result.v3_gms_quickfreeze = true;
                                classV3 = true;
                                result.v3_note = "GreezeManagerService.triggerGMSLimitAction -> return-void";
                                dexModified = true;
                            } else if (m.getName().equals("isAllowBroadcast") && m.getImplementation() != null) {
                                int paramCount = 0;
                                for (CharSequence pt : m.getParameterTypes()) paramCount++;
                                // Expected (int callingUid, String callerPkg, int calleeUid, String calleePkg, String action)Z.
                                // Check return type, parameter types, and that v0/v1 are locals, so a reordered
                                // signature is skipped instead of causing an ART VerifyError at boot.
                                boolean returnOk = m.getReturnType().equals("Z") || m.getReturnType().equals("I");
                                boolean sigOk = paramCount == 5
                                    && returnOk
                                    && DexUtils.paramTypeIs(m, 3, "Ljava/lang/String;")
                                    && DexUtils.paramTypeIs(m, 4, "Ljava/lang/String;")
                                    && m.getImplementation().getRegisterCount() - DexUtils.paramRegCount(m) >= 2;
                                if (paramCount == 5 && !sigOk) {
                                    System.err.println("    -> [SKIP] GreezeManagerService.isAllowBroadcast has an unexpected signature/frame");
                                }
                                if (sigOk) {
                                    System.out.println("    -> Injecting FcmWakeFilter hook into GreezeManagerService.isAllowBroadcast (5 params)");
                                    MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
                                    int totalRegs = mut.getRegisterCount();
                                    // p0 is this, p1: callingUid, p2: callerPackage, p3: calleeUid, p4: calleePkgName, p5: action
                                    int p4 = DexUtils.paramRegister(m, totalRegs, 3);
                                    int p5 = DexUtils.paramRegister(m, totalRegs, 4);

                                    Label continueLabel = mut.newLabelForIndex(0);

                                    ImmutableMethodReference checkGreezeRef = new ImmutableMethodReference(
                                        "Lcom/android/server/am/FcmWakeFilter;", "checkGreezeBroadcastAllow",
                                        Arrays.asList("Ljava/lang/String;", "Ljava/lang/String;"), "I");

                                    int cur = 0;
                                    mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, 0, p5));
                                    mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, 1, p4));
                                    mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 2, 0, 1, 0, 0, 0, checkGreezeRef));
                                    mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, 0));
                                    mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_LTZ, 0, continueLabel));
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
                                        mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.RETURN, 0));
                                    }

                                    methods.add(new ImmutableMethod(
                                        m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                        m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
                                    result.v2_screenoff_thaw = true;
                                    classV2 = true;
                                    result.v2_note = "GreezeManagerService.isAllowBroadcast (Screen-OFF C2DM Thaw)";
                                    dexModified = true;
                                    System.out.println("    -> [PASS] Dynamic Screen-OFF Greezer check injected into GreezeManagerService.isAllowBroadcast");
                                } else {
                                    methods.add(m);
                                }
                            } else if (m.getName().equals("isGmsApp") && m.getReturnType().equals("Z") && m.getImplementation() != null) {
                                int stubRegs = DexUtils.paramRegCount(m) + 1; // v0 is a dedicated local (safe even for 0-arg static)
                                System.out.println("    -> Rewriting isGmsApp("
                                    + String.join("", m.getParameterTypes()) + ")Z to return false (GMS screen-off thaw, "
                                    + stubRegs + " regs)");
                                List<com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction> insns = Arrays.asList(
                                    new ImmutableInstruction11n(Opcode.CONST_4, 0, 0),
                                    new ImmutableInstruction11x(Opcode.RETURN, 0)
                                );
                                ImmutableMethodImplementation newImpl = new ImmutableMethodImplementation(stubRegs, insns, null, null);
                                methods.add(new ImmutableMethod(
                                    m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                    m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), newImpl));
                                dexModified = true;
                            } else {
                                methods.add(m);
                            }
                        }
                        if (curDexIdx < firstGreezeDexIdx) {
                            firstGreezeDexIdx = curDexIdx;
                            firstGreezeV2 = classV2;
                            firstGreezeV3 = classV3;
                        }
                        classesList.add(new ImmutableClassDef(
                            cd.getType(), cd.getAccessFlags(), cd.getSuperclass(), cd.getInterfaces(),
                            cd.getSourceFile(), cd.getAnnotations(), cd.getFields(), methods));

                    // Vector 8: PolicyManager (PRESERVED: CN_MODEL remains true to maintain handleCpuHighLoad & FloatWindowScene)
                    } else if (type.equals("Lcom/miui/server/greeze/PolicyManager;")) {
                        System.out.println("  -> Skipping PolicyManager.CN_MODEL modification (preserving native China ROM scheduling)");
                        classesList.add(cd);

                    // Vector 9: AurogonFilterManager (Signal CANNOT_FREEZE for GMS)
                    } else if (type.equals("Lcom/miui/server/greeze/AurogonFilterManager;")) {
                        System.out.println("  -> Located AurogonFilterManager in " + entryName);
                        boolean hasContinueReasonField = false;
                        for (Field f : cd.getFields()) {
                            if ("mContinueReason".equals(f.getName()) && "I".equals(f.getType())
                                    && !AccessFlags.STATIC.isSet(f.getAccessFlags())) {
                                hasContinueReasonField = true;
                                break;
                            }
                        }
                        List<Method> methods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            List<? extends CharSequence> params = m.getParameterTypes();
                            boolean isTargetFilter = hasContinueReasonField
                                && m.getName().equals("filter") && m.getReturnType().equals("Z")
                                && !AccessFlags.STATIC.isSet(m.getAccessFlags())
                                && params != null && params.size() == 3
                                && "I".equals(params.get(0).toString())
                                && "Ljava/lang/String;".equals(params.get(1).toString())
                                && "I".equals(params.get(2).toString())
                                && m.getImplementation() != null;
                            if (isTargetFilter) {
                                MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
                                int totalRegs = mut.getRegisterCount();
                                int locals = totalRegs - DexUtils.paramRegCount(m);
                                int p0 = locals; // instance method: this is right after locals
                                int p2 = DexUtils.paramRegister(m, totalRegs, 1);
                                boolean needsAuxForThis = (p0 >= 16);
                                if (locals < (needsAuxForThis ? 2 : 1) || p0 < 0 || p2 < 0) {
                                    System.err.println("    -> [WARNING] AurogonFilterManager.filter has unexpected register configuration: totalRegs=" + totalRegs + ", p0=" + p0 + ", p2=" + p2);
                                    methods.add(m);
                                    continue;
                                }
                                int scratchReg = 0;
                                int auxReg = 1;
                                Label cont = mut.newLabelForIndex(0);
                                ImmutableMethodReference shieldRef = new ImmutableMethodReference(
                                    "Lcom/android/server/am/FcmWakeFilter;", "shouldShieldFromFreeze",
                                    Collections.singletonList("Ljava/lang/String;"), "Z");
                                int cur = 0;
                                mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, scratchReg, p2));
                                mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, scratchReg, 0, 0, 0, 0, shieldRef));
                                mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, scratchReg));
                                mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, scratchReg, cont));
                                // Set this.mContinueReason = 64 (isNoRestrictApp / MSG_FILTER_NO_RESTRICT_CASE)
                                ImmutableFieldReference reasonField = new ImmutableFieldReference(
                                    "Lcom/miui/server/greeze/AurogonFilterManager;", "mContinueReason", "I");
                                mut.addInstruction(cur++, new BuilderInstruction21s(Opcode.CONST_16, scratchReg, 64));
                                int thisOperand = p0;
                                if (p0 >= 16) {
                                    mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, auxReg, p0));
                                    thisOperand = auxReg;
                                }
                                mut.addInstruction(cur++, new BuilderInstruction22c(Opcode.IPUT, scratchReg, thisOperand, reasonField));
                                // false = CANNOT_FREEZE in PolicyMaker line 195
                                mut.addInstruction(cur++, new BuilderInstruction11n(Opcode.CONST_4, scratchReg, 0));
                                mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.RETURN, scratchReg));
                                System.out.println("    -> Injected GMS + 15s Wake Grace freeze shield into AurogonFilterManager.filter");
                                result.v9_aurogon_filter = true;
                                result.v9_note = "AurogonFilterManager.filter: FcmWakeFilter.shouldShieldFromFreeze (GMS + 15s Wake Grace, reason 64)";
                                dexModified = true;
                                methods.add(new ImmutableMethod(
                                    m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                    m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
                            } else {
                                if (!hasContinueReasonField && m.getName().equals("filter")) {
                                    System.err.println("    -> [SKIP] AurogonFilterManager missing mContinueReason:I field");
                                }
                                methods.add(m);
                            }
                        }
                        classesList.add(new ImmutableClassDef(
                            cd.getType(), cd.getAccessFlags(), cd.getSuperclass(), cd.getInterfaces(),
                            cd.getSourceFile(), cd.getAnnotations(), cd.getFields(), methods));

                    // Vector 4: BroadcastQueueModernStubImpl.checkApplicationAutoStart -> IS_INTERNATIONAL_BUILD = 1
                    } else if (type.equals("Lcom/android/server/am/BroadcastQueueModernStubImpl;")) {
                        bqOccurrences++;
                        int curDexIdx = DexUtils.parseDexIndex(entryName);
                        if (bqOccurrences > 1) {
                            System.out.println("  -> [WARNING] Duplicate BroadcastQueueModernStubImpl found in " + entryName
                                + " (ported ROM shadowing risk; ART loads lowest-index DEX first)");
                        } else {
                            System.out.println("  -> Located BroadcastQueueModernStubImpl in " + entryName);
                        }
                        boolean classV4 = false;
                        List<Method> methods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            if (m.getName().equals("checkApplicationAutoStart") && m.getImplementation() != null) {
                                System.out.println("    -> Patching checkApplicationAutoStart for IS_INTERNATIONAL_BUILD bypass");
                                MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());

                                int replaceIdx = -1;
                                int targetReg = 2; // default v2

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
                                    classV4 = true;
                                    result.v4_note = "BroadcastQueueModernStubImpl.checkApplicationAutoStart (IS_INTERNATIONAL_BUILD -> const 1)";
                                    dexModified = true;
                                    methods.add(new ImmutableMethod(
                                        m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                        m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
                                } else if (DexUtils.hasC2dmAutoStartBypass(mut)) {
                                    // Ported ROMs often ship this gate already forced open (the IS_INTERNATIONAL_BUILD
                                    // read is gone, the C2DM action check remains). Nothing to patch, same result.
                                    System.out.println("    -> [PASS] C2DM auto-start gate is already open in this ROM (no IS_INTERNATIONAL_BUILD read)");
                                    result.v4_autostart_bypass = true;
                                    classV4 = true;
                                    result.v4_note = "BroadcastQueueModernStubImpl.checkApplicationAutoStart (already bypassed by ROM)";
                                    methods.add(m);
                                } else {
                                    System.err.println("    -> [WARNING] Build.IS_INTERNATIONAL_BUILD instruction not found in BroadcastQueueModernStubImpl#checkApplicationAutoStart");
                                    methods.add(m);
                                }
                            } else {
                                methods.add(m);
                            }
                        }
                        if (curDexIdx < firstBqDexIdx) {
                            firstBqDexIdx = curDexIdx;
                            firstBqV4 = classV4;
                        }
                        classesList.add(new ImmutableClassDef(
                            cd.getType(), cd.getAccessFlags(), cd.getSuperclass(), cd.getInterfaces(),
                            cd.getSourceFile(), cd.getAnnotations(), cd.getFields(), methods));

                    // Vector 17: ActivityManagerServiceImpl.checkRunningCompatibility (Filter-Driven Wake Path)
                    } else if (type.equals("Lcom/android/server/am/ActivityManagerServiceImpl;")) {
                        System.out.println("  -> Located ActivityManagerServiceImpl in " + entryName);
                        List<Method> methods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            List<? extends CharSequence> params = m.getParameterTypes();
                            if (m.getName().equals("checkRunningCompatibility") && params.size() == 4
                                    && params.get(0).toString().equals("Landroid/content/ComponentName;")
                                    && m.getImplementation() != null) {
                                System.out.println("    -> Hooking checkRunningCompatibility(ComponentName,...) with FcmWakeFilter");
                                MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
                                int totalRegs = mut.getRegisterCount();
                                int compReg = DexUtils.paramRegister(m, totalRegs, 0);
                                if (compReg == -1) {
                                    System.err.println("    -> [SKIP] cannot resolve the ComponentName register in checkRunningCompatibility" + params);
                                    methods.add(m);
                                    continue;
                                }

                                int replaceIdx = -1;
                                int targetReg = -1;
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
                                    ImmutableMethodReference hookRef = new ImmutableMethodReference(
                                        "Lcom/android/server/am/FcmWakeFilter;", "shouldAllowRunningCompatibility",
                                        Collections.singletonList("Landroid/content/ComponentName;"), "Z");
                                    mut.replaceInstruction(replaceIdx, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, targetReg, compReg));
                                    mut.addInstruction(replaceIdx + 1, new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, targetReg, 1, hookRef));
                                    mut.addInstruction(replaceIdx + 2, new BuilderInstruction11x(Opcode.MOVE_RESULT, targetReg));

                                    result.v17_running_compat = true;
                                    result.v17_note = "ActivityManagerServiceImpl.checkRunningCompatibility (Filter-Mode Hook)";
                                    dexModified = true;
                                    System.out.println("    -> [PASS] Hooked checkRunningCompatibility with FcmWakeFilter.shouldAllowRunningCompatibility");
                                    methods.add(new ImmutableMethod(
                                        m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                        m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
                                } else {
                                    System.err.println("    -> [WARNING] Build.IS_INTERNATIONAL_BUILD not found in checkRunningCompatibility");
                                    methods.add(m);
                                }
                            } else {
                                methods.add(m);
                            }
                        }
                        classesList.add(new ImmutableClassDef(
                            cd.getType(), cd.getAccessFlags(), cd.getSuperclass(), cd.getInterfaces(),
                            cd.getSourceFile(), cd.getAnnotations(), cd.getFields(), methods));

                    // Vector 18: NotificationManagerServiceImpl.checkFullScreenIntent (Filter-Driven VoIP Call Screen)
                    } else if (type.equals("Lcom/android/server/notification/NotificationManagerServiceImpl;")) {
                        System.out.println("  -> Located NotificationManagerServiceImpl in " + entryName);
                        List<Method> methods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            if (m.getName().equals("checkFullScreenIntent") && m.getReturnType().equals("V") && m.getImplementation() != null) {
                                System.out.println("    -> Hooking checkFullScreenIntent with FcmWakeFilter");
                                MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
                                int totalRegs = mut.getRegisterCount();
                                int pkgIdx = DexUtils.lastParamIndex(m);
                                int pkgReg = DexUtils.paramRegister(m, totalRegs, pkgIdx);
                                if (!DexUtils.paramTypeIs(m, pkgIdx, "Ljava/lang/String;") || pkgReg == -1) {
                                    System.err.println("    -> [SKIP] checkFullScreenIntent does not end in a String parameter" + m.getParameterTypes());
                                    methods.add(m);
                                    continue;
                                }

                                int replaceIdx = -1;
                                int targetReg = -1;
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
                                    ImmutableMethodReference hookRef = new ImmutableMethodReference(
                                        "Lcom/android/server/am/FcmWakeFilter;", "shouldBypassFullScreenIntent",
                                        Collections.singletonList("Ljava/lang/String;"), "Z");
                                    mut.replaceInstruction(replaceIdx, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, targetReg, pkgReg));
                                    mut.addInstruction(replaceIdx + 1, new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, targetReg, 1, hookRef));
                                    mut.addInstruction(replaceIdx + 2, new BuilderInstruction11x(Opcode.MOVE_RESULT, targetReg));

                                    result.v18_fullscreen_intent = true;
                                    result.v18_note = "NotificationManagerServiceImpl.checkFullScreenIntent (Filter-Mode Hook)";
                                    dexModified = true;
                                    System.out.println("    -> [PASS] Hooked checkFullScreenIntent with FcmWakeFilter.shouldBypassFullScreenIntent");
                                    methods.add(new ImmutableMethod(
                                        m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                        m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
                                } else {
                                    System.err.println("    -> [WARNING] Build.IS_INTERNATIONAL_BUILD not found in checkFullScreenIntent");
                                    methods.add(m);
                                }
                            } else if (isUnfoldTarget(m)) {
                                sawFoldCandidate = true;
                                Method patchedFold = hookUnfoldPredicate(m);
                                if (patchedFold != null) {
                                    methods.add(patchedFold);
                                    result.v21_unfold_notif = true;
                                    result.v21_note = appendFoldNote(result.v21_note, "NotificationManagerServiceImpl." + m.getName());
                                    dexModified = true;
                                    System.out.println("    -> [PASS] Hooked NotificationManagerServiceImpl." + m.getName() + " with FcmWakeFilter.shouldPreventFold");
                                } else {
                                    methods.add(m);
                                }
                            } else {
                                methods.add(m);
                            }
                        }
                        classesList.add(new ImmutableClassDef(
                            cd.getType(), cd.getAccessFlags(), cd.getSuperclass(), cd.getInterfaces(),
                            cd.getSourceFile(), cd.getAnnotations(), cd.getFields(), methods));

                    // Vector 21 (secondary target): NotificationFilterHelper fold/unimportant predicates
                    } else if (type.equals("Lcom/android/server/notification/NotificationFilterHelper;")) {
                        System.out.println("  -> Located NotificationFilterHelper in " + entryName);
                        List<Method> methods = new ArrayList<>();
                        boolean filterModified = false;
                        for (Method m : cd.getMethods()) {
                            boolean isFold = isUnfoldTarget(m);
                            if (isFold) sawFoldCandidate = true;
                            Method patchedFold = isFold ? hookUnfoldPredicate(m) : null;
                            if (patchedFold != null) {
                                methods.add(patchedFold);
                                result.v21_unfold_notif = true;
                                result.v21_note = appendFoldNote(result.v21_note, "NotificationFilterHelper." + m.getName());
                                dexModified = true;
                                filterModified = true;
                                System.out.println("    -> [PASS] Hooked NotificationFilterHelper." + m.getName() + " with FcmWakeFilter.shouldPreventFold");
                            } else {
                                methods.add(m);
                            }
                        }
                        if (filterModified) {
                            classesList.add(new ImmutableClassDef(
                                cd.getType(), cd.getAccessFlags(), cd.getSuperclass(), cd.getInterfaces(),
                                cd.getSourceFile(), cd.getAnnotations(), cd.getFields(), methods));
                        } else {
                            classesList.add(cd);
                        }

                    // Vector 19: AlarmManagerServiceStubImpl.init (IS_INTERNATIONAL_BUILD -> const 1)
                    } else if (type.equals("Lcom/android/server/alarm/AlarmManagerServiceStubImpl;")) {
                        System.out.println("  -> Located AlarmManagerServiceStubImpl in " + entryName);
                        List<Method> methods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            if (m.getName().equals("init") && m.getImplementation() != null) {
                                System.out.println("    -> Patching AlarmManagerServiceStubImpl.init for IS_INTERNATIONAL_BUILD bypass");
                                MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());

                                int idx = 0;
                                boolean patchedInit = false;
                                for (BuilderInstruction ins : mut.getInstructions()) {
                                    if (ins instanceof BuilderInstruction21c && ins.getOpcode() == Opcode.SGET_BOOLEAN) {
                                        BuilderInstruction21c refIns = (BuilderInstruction21c) ins;
                                        if (refIns.getReference() instanceof FieldReference) {
                                            FieldReference fr = (FieldReference) refIns.getReference();
                                            if (fr.getName().equals("IS_INTERNATIONAL_BUILD") && fr.getDefiningClass().contains("Build")) {
                                                int targetReg = refIns.getRegisterA();
                                                mut.replaceInstruction(idx, targetReg < 16
                                                    ? new BuilderInstruction11n(Opcode.CONST_4, targetReg, 1)
                                                    : new BuilderInstruction21s(Opcode.CONST_16, targetReg, 1));
                                                result.v19_alarm_whitelist = true;
                                                result.v19_note = "AlarmManagerServiceStubImpl.init (IS_INTERNATIONAL_BUILD -> const 1)";
                                                dexModified = true;
                                                patchedInit = true;
                                                System.out.println("    -> Replaced Build.IS_INTERNATIONAL_BUILD with const v" + targetReg + ", 1 in init");
                                                break;
                                            }
                                        }
                                    }
                                    idx++;
                                }

                                if (patchedInit) {
                                    methods.add(new ImmutableMethod(
                                        m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                        m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
                                } else {
                                    methods.add(m);
                                }
                            } else {
                                methods.add(m);
                            }
                        }
                        classesList.add(new ImmutableClassDef(
                            cd.getType(), cd.getAccessFlags(), cd.getSuperclass(), cd.getInterfaces(),
                            cd.getSourceFile(), cd.getAnnotations(), cd.getFields(), methods));

                    // Vector 20: ProcessManagerService.isForceStopEnable (keep notifications on recents clean)
                    } else if (type.equals("Lcom/android/server/am/ProcessManagerService;")) {
                        System.out.println("  -> Located ProcessManagerService in " + entryName);
                        List<Method> methods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            Method patched = isForceStopEnableTarget(m) ? hookIsForceStopEnable(m) : null;
                            if (patched != null) {
                                methods.add(patched);
                                result.v20_keep_notifications = true;
                                result.v20_note = "ProcessManagerService.isForceStopEnable (kill instead of force-stop for kept apps)";
                                dexModified = true;
                                System.out.println("    -> [PASS] Hooked isForceStopEnable with FcmWakeFilter.shouldKeepNotificationsOnClean");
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

                // Inject FcmWakeFilter and any spilled classes into designated carrier entry to prevent 64K table overflow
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
                        workDir, "patched_hyperos3_a16_cn_miui_", entryName, carrierEntryName,
                        classesList, spilledClasses, entryOpcodes, Hyperos3A16CnMiuiServicesPatcher::isProtectedClass);
                    replacementDexMap.put(entryName, patchedBytes);
                    System.out.println("  -> [PASS] Patched and buffered " + entryName + " (" + patchedBytes.length + " bytes)");
                }
            }

            // If carrierEntryName was a newly allocated DEX entry (not present in original JAR), synthesize it safely
            if (!replacementDexMap.containsKey(carrierEntryName) && (!fcmFilterClassDefs.isEmpty() || !spilledClasses.isEmpty())) {
                List<ClassDef> carrierClasses = new ArrayList<>();
                carrierClasses.addAll(fcmFilterClassDefs);
                carrierClasses.addAll(spilledClasses);
                spilledClasses.clear();
                DexUtils.writeOverflowDexes(
                    workDir, "patched_hyperos3_a16_cn_miui_", entryNames, replacementDexMap,
                    carrierClasses, carrierEntryName, detectedOpcodes, Hyperos3A16CnMiuiServicesPatcher::isProtectedClass);
            }

            // If there are still spilled classes (e.g. carrier entry itself had to spill), split across overflow DEXs safely
            if (!spilledClasses.isEmpty()) {
                DexUtils.writeOverflowDexes(
                    workDir, "patched_hyperos3_a16_cn_miui_", entryNames, replacementDexMap,
                    spilledClasses, null, detectedOpcodes, Hyperos3A16CnMiuiServicesPatcher::isProtectedClass);
            }

            if (firstGreezeDexIdx != Integer.MAX_VALUE) {
                if (!firstGreezeV2) result.v2_screenoff_thaw = false;
                if (!firstGreezeV3) result.v3_gms_quickfreeze = false;
            }
            if (firstBqDexIdx != Integer.MAX_VALUE && !firstBqV4) {
                result.v4_autostart_bypass = false;
            }

            if (!result.v2_screenoff_thaw) {
                result.details += "[FAIL] Vector 2: GreezeManagerService.isAllowBroadcast() not found. ";
            }
            if (!result.v3_gms_quickfreeze) {
                result.details += "[FAIL] Vector 3: GreezeManagerService.triggerGMSLimitAction() not found. ";
            }
            if (!result.v4_autostart_bypass) {
                result.details += "[FAIL] Vector 4: BroadcastQueueModernStubImpl.checkApplicationAutoStart() not found. ";
            }

            if (!result.isAllMiuiServicesSuccess()) {
                result.success = false;
                return result;
            }

            // Release MultiDexContainer backing buffers before repacking to minimize peak heap under -Xmx512m.
            container = null;

            System.out.println("[HyperOS 3.0 / A16 CN miui-services.jar] Repacking with 4-byte DEX alignment...");
            AlignedJarRepacker.repackJar(sourceJar, replacementDexMap, destJar);

            List<String> applied = new ArrayList<>();
            applied.add("2");
            applied.add("3");
            applied.add("4");
            if (result.v9_aurogon_filter) applied.add("9");
            if (result.v17_running_compat) applied.add("17");
            if (result.v18_fullscreen_intent) applied.add("18");
            if (result.v19_alarm_whitelist) applied.add("19");
            if (result.v20_keep_notifications) applied.add("20");
            if (result.v21_unfold_notif) applied.add("21");

            if (!result.v21_unfold_notif && (result.v21_note == null || result.v21_note.isEmpty())) {
                result.v21_note = sawFoldCandidate
                    ? "Fold method signature unsupported"
                    : "N/A in framework (managed via com.miui.notification provider)";
            }

            result.success = true;
            result.details = "Vectors " + String.join(", ", applied) + " successfully applied to HyperOS CN miui-services.jar";
            return result;

        } catch (Exception e) {
            result.success = false;
            result.details = "Exception during HyperOS 3.0 A16 CN miui-services.jar patching: " + e.getMessage();
            e.printStackTrace();
            return result;
        }
    }

    private static boolean isProtectedClass(String type) {
        return type.equals("Lcom/miui/server/greeze/GreezeManagerService;")
            || type.equals("Lcom/android/server/am/BroadcastQueueModernStubImpl;")
            || type.equals("Lcom/android/server/am/BroadcastQueueImpl;")
            || type.equals("Lcom/android/server/notification/NotificationManagerServiceImpl;")
            || type.equals("Lcom/android/server/notification/NotificationFilterHelper;")
            || type.equals("Lcom/android/server/am/ActivityManagerServiceImpl;")
            || type.equals("Lcom/android/server/alarm/AlarmManagerServiceStubImpl;")
            || type.equals("Lcom/android/server/am/ProcessManagerService;")
            || type.equals("Lcom/miui/server/greeze/PolicyManager;")
            || type.equals("Lcom/miui/server/greeze/AurogonFilterManager;")
            || DexUtils.isFcmWakeFilterType(type);
    }

    private static boolean isUnfoldTarget(Method m) {
        if (m.getImplementation() == null || !m.getReturnType().equals("Z")) {
            return false;
        }
        String name = m.getName();
        return name.equals("isFoldNotification")
            || name.equals("shouldFoldNotification")
            || name.equals("isNeedFold")
            || name.equals("shouldFold")
            || name.equals("isUnimportantNotification")
            || name.equals("isUnimportant")
            || name.equals("canFold");
    }

    private static String appendFoldNote(String existing, String site) {
        if (existing == null || existing.isEmpty()) {
            return site + " (Unimportant Fold Protection)";
        }
        return existing + ", " + site;
    }

    /**
     * Prepends an opt-in fold bypass to verified notification fold/unimportant predicates:
     *   if (FcmWakeFilter.shouldPreventFold(pkg)) return false;
     * Only hooks methods with a verified String, StatusBarNotification, or NotificationRecord
     * parameter and at least 1 local register; skips safely otherwise.
     */
    private static Method hookUnfoldPredicate(Method m) {
        MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
        int totalRegs = mut.getRegisterCount();
        int locals = totalRegs - DexUtils.paramRegCount(m);
        if (locals < 1) {
            return null;
        }

        List<? extends CharSequence> params = m.getParameterTypes();
        int strIdx = -1;
        int strCount = 0;
        int sbnIdx = -1;
        int recIdx = -1;
        for (int i = 0; i < params.size(); i++) {
            String pt = params.get(i).toString();
            if (pt.equals("Ljava/lang/String;")) {
                if (strIdx == -1) strIdx = i;
                strCount++;
            } else if (sbnIdx == -1 && pt.equals("Landroid/service/notification/StatusBarNotification;")) {
                sbnIdx = i;
            } else if (recIdx == -1 && pt.equals("Lcom/android/server/notification/NotificationRecord;")) {
                recIdx = i;
            }
        }

        int s = 0; // v0 is a guaranteed local (locals >= 1)
        Label stock = mut.newLabelForIndex(0);
        ImmutableMethodReference unfoldRef = new ImmutableMethodReference(
            "Lcom/android/server/am/FcmWakeFilter;", "shouldPreventFold",
            Collections.singletonList("Ljava/lang/String;"), "Z");
        int cur = 0;

        if (sbnIdx >= 0) {
            int sbnReg = DexUtils.paramRegister(m, totalRegs, sbnIdx);
            if (sbnReg < 0) return null;
            ImmutableMethodReference getPkgRef = new ImmutableMethodReference(
                "Landroid/service/notification/StatusBarNotification;", "getPackageName",
                Collections.emptyList(), "Ljava/lang/String;");
            mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, s, sbnReg));
            mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, s, stock));
            mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 1, s, 0, 0, 0, 0, getPkgRef));
            mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, s));
        } else if (recIdx >= 0) {
            int recReg = DexUtils.paramRegister(m, totalRegs, recIdx);
            if (recReg < 0) return null;
            ImmutableMethodReference getSbnRef = new ImmutableMethodReference(
                "Lcom/android/server/notification/NotificationRecord;", "getSbn",
                Collections.emptyList(), "Landroid/service/notification/StatusBarNotification;");
            ImmutableMethodReference getPkgRef = new ImmutableMethodReference(
                "Landroid/service/notification/StatusBarNotification;", "getPackageName",
                Collections.emptyList(), "Ljava/lang/String;");
            mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, s, recReg));
            mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, s, stock));
            mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 1, s, 0, 0, 0, 0, getSbnRef));
            mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, s));
            mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, s, stock));
            mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 1, s, 0, 0, 0, 0, getPkgRef));
            mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, s));
        } else if (strIdx >= 0 && strCount == 1) {
            // Only use raw String fallback when there is unambiguously a single String param (never pick channelId/key).
            int pkgReg = DexUtils.paramRegister(m, totalRegs, strIdx);
            if (pkgReg < 0) return null;
            mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, s, pkgReg));
        } else {
            return null;
        }

        mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, s, stock));
        mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, s, 0, 0, 0, 0, unfoldRef));
        mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, s));
        mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, s, stock));
        mut.addInstruction(cur++, new BuilderInstruction11n(Opcode.CONST_4, s, 0));
        mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.RETURN, s));

        return new ImmutableMethod(
            m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
            m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut);
    }
    private static boolean isForceStopEnableTarget(Method m) {
        List<? extends CharSequence> params = m.getParameterTypes();
        return m.getName().equals("isForceStopEnable") && m.getReturnType().equals("Z")
            && !AccessFlags.STATIC.isSet(m.getAccessFlags())
            && params.size() == 2
            && params.get(0).toString().equals("Lcom/android/server/am/ProcessRecord;")
            && params.get(1).toString().equals("I")
            && m.getImplementation() != null;
    }

    /**
     * Prepends to isForceStopEnable(ProcessRecord app, int policy):
     *   if (app != null && app.info != null
     *           && FcmWakeFilter.shouldKeepNotificationsOnClean(app.info.packageName)) return false;
     * false makes ProcessCleanerBase kill only the process, as on Global ROMs, so the
     * notifications of a kept app survive "clear all" and the automatic idle kill.
     * Returns null (method left stock) when the frame does not allow a safe preamble.
     */
    private static Method hookIsForceStopEnable(Method m) {
        MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
        int totalRegs = mut.getRegisterCount();
        int appReg = DexUtils.paramRegister(m, totalRegs, 0);
        int locals = totalRegs - DexUtils.paramRegCount(m);
        if (appReg < 0 || locals < 1) {
            System.err.println("    -> [SKIP] isForceStopEnable has an unexpected frame: regs=" + totalRegs + ", app=v" + appReg);
            return null;
        }
        // Reuse the ProcessRecord.info reference the method itself reads, so the hook never
        // names a field this ROM does not have.
        FieldReference infoField = null;
        for (BuilderInstruction ins : mut.getInstructions()) {
            if (ins.getOpcode() != Opcode.IGET_OBJECT || !(ins instanceof ReferenceInstruction)) continue;
            Reference ref = ((ReferenceInstruction) ins).getReference();
            if (ref instanceof FieldReference) {
                FieldReference fr = (FieldReference) ref;
                if (fr.getDefiningClass().equals("Lcom/android/server/am/ProcessRecord;")
                        && fr.getType().equals("Landroid/content/pm/ApplicationInfo;")) {
                    infoField = fr;
                    break;
                }
            }
        }
        if (infoField == null) {
            System.err.println("    -> [SKIP] isForceStopEnable does not read ProcessRecord.info on this ROM");
            return null;
        }
        int s = 0; // scratch: v0 is a local because locals >= 1
        Label stock = mut.newLabelForIndex(0);
        ImmutableFieldReference pkgField = new ImmutableFieldReference(
            "Landroid/content/pm/ApplicationInfo;", "packageName", "Ljava/lang/String;");
        ImmutableMethodReference keepRef = new ImmutableMethodReference(
            "Lcom/android/server/am/FcmWakeFilter;", "shouldKeepNotificationsOnClean",
            Collections.singletonList("Ljava/lang/String;"), "Z");
        int cur = 0;
        // Move appReg into v0 via move-object/from16 so any appReg (including >= 16) works with 4-bit IGET_OBJECT.
        mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, s, appReg));
        mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, s, stock));
        mut.addInstruction(cur++, new BuilderInstruction22c(Opcode.IGET_OBJECT, s, s, infoField));
        mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, s, stock));
        mut.addInstruction(cur++, new BuilderInstruction22c(Opcode.IGET_OBJECT, s, s, pkgField));
        mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, s, 0, 0, 0, 0, keepRef));
        mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, s));
        mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, s, stock));
        mut.addInstruction(cur++, new BuilderInstruction11n(Opcode.CONST_4, s, 0));
        mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.RETURN, s));
        return new ImmutableMethod(
            m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
            m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut);
    }
}
