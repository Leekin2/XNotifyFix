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
import com.android.tools.smali.dexlib2.iface.DexFile;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MultiDexContainer;
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.reference.FieldReference;
import com.android.tools.smali.dexlib2.iface.reference.Reference;
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation;
import com.android.tools.smali.dexlib2.immutable.instruction.*;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableFieldReference;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference;
import com.android.tools.smali.dexlib2.writer.pool.DexPool;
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
                DexFileFactory.loadDexContainer(sourceJar, Opcodes.getDefault());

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

                boolean dexModified = false;
                List<ClassDef> classesList = new ArrayList<>();

                for (ClassDef cd : dexFile.getClasses()) {
                    String type = cd.getType();

                    // Vector 2 & 3: GreezeManagerService (Vector 2: Screen-OFF C2DM Thaw, Vector 3: GMS Quick-Freeze Neutralizer)
                    if (type.equals("Lcom/miui/server/greeze/GreezeManagerService;")) {
                        System.out.println("  -> Located GreezeManagerService in " + entryName);
                        List<Method> methods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            if (m.getName().equals("triggerGMSLimitAction") && m.getReturnType().equals("V")) {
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
                                result.v3_note = "GreezeManagerService.triggerGMSLimitAction -> return-void";
                                dexModified = true;
                            } else if (m.getName().equals("isAllowBroadcast") && m.getImplementation() != null) {
                                int paramCount = 0;
                                for (CharSequence pt : m.getParameterTypes()) paramCount++;
                                // Expected (int callingUid, String callerPkg, int calleeUid, String calleePkg, String action).
                                // Check the types and that v0/v1 are locals, so a reordered signature is skipped
                                // instead of handing the hook a non-String (an ART VerifyError at boot).
                                boolean sigOk = paramCount == 5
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
                                    mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.RETURN, 0));

                                    methods.add(new ImmutableMethod(
                                        m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                        m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
                                    result.v2_screenoff_thaw = true;
                                    result.v2_note = "GreezeManagerService.isAllowBroadcast (Screen-OFF C2DM Thaw)";
                                    dexModified = true;
                                    System.out.println("    -> [PASS] Dynamic Screen-OFF Greezer check injected into GreezeManagerService.isAllowBroadcast");
                                } else {
                                    methods.add(m);
                                }
                            } else if (m.getName().equals("isGmsApp") && m.getReturnType().equals("Z")) {
                                int stubRegs = DexUtils.paramRegCount(m);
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
                        List<Method> methods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            List<? extends CharSequence> params = m.getParameters();
                            boolean isTargetFilter = m.getName().equals("filter") && m.getReturnType().equals("Z")
                                && params != null && params.size() == 3
                                && "I".equals(params.get(0).toString())
                                && "Ljava/lang/String;".equals(params.get(1).toString())
                                && "I".equals(params.get(2).toString())
                                && m.getImplementation() != null;
                            if (isTargetFilter) {
                                MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
                                int totalRegs = mut.getRegisterCount();
                                int p0 = totalRegs - DexUtils.paramRegCount(m);
                                int p2 = DexUtils.paramRegister(m, totalRegs, 1);
                                if (totalRegs < 5 || totalRegs > 16 || p0 < 0 || p2 < 0 || p0 >= 16 || p2 >= 16) {
                                    System.err.println("    -> [WARNING] AurogonFilterManager.filter has unexpected register configuration: totalRegs=" + totalRegs + ", p0=" + p0 + ", p2=" + p2);
                                    methods.add(m);
                                    continue;
                                }
                                // Since totalRegs >= 5, v0 is a local register (v0 < p0), guaranteed distinct from this (p0)
                                int scratchReg = 0;
                                Label cont = mut.newLabelForIndex(0);
                                int cur = 0;
                                mut.addInstruction(cur++, new BuilderInstruction21c(Opcode.CONST_STRING, scratchReg, new ImmutableStringReference("com.google.android.gms")));
                                mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 2, scratchReg, p2, 0, 0, 0,
                                    new ImmutableMethodReference("Ljava/lang/String;", "equals", Collections.singletonList("Ljava/lang/Object;"), "Z")));
                                mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, scratchReg));
                                mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, scratchReg, cont));
                                // Set this.mContinueReason = 64 (isNoRestrictApp / MSG_FILTER_NO_RESTRICT_CASE)
                                ImmutableFieldReference reasonField = new ImmutableFieldReference(
                                    "Lcom/miui/server/greeze/AurogonFilterManager;", "mContinueReason", "I");
                                mut.addInstruction(cur++, new BuilderInstruction21s(Opcode.CONST_16, scratchReg, 64));
                                mut.addInstruction(cur++, new BuilderInstruction22c(Opcode.IPUT, scratchReg, p0, reasonField));
                                // false = CANNOT_FREEZE in PolicyMaker line 195
                                mut.addInstruction(cur++, new BuilderInstruction11n(Opcode.CONST_4, scratchReg, 0));
                                mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.RETURN, scratchReg));
                                System.out.println("    -> Injected GMS freeze shield into AurogonFilterManager.filter");
                                result.v9_aurogon_filter = true;
                                result.v9_note = "AurogonFilterManager.filter: GMS returns false with reason 64 (CANNOT_FREEZE)";
                                dexModified = true;
                                methods.add(new ImmutableMethod(
                                    m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                    m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
                            } else {
                                methods.add(m);
                            }
                        }
                        classesList.add(new ImmutableClassDef(
                            cd.getType(), cd.getAccessFlags(), cd.getSuperclass(), cd.getInterfaces(),
                            cd.getSourceFile(), cd.getAnnotations(), cd.getFields(), methods));

                    // Vector 4: BroadcastQueueModernStubImpl.checkApplicationAutoStart -> IS_INTERNATIONAL_BUILD = 1
                    } else if (type.equals("Lcom/android/server/am/BroadcastQueueModernStubImpl;")) {
                        System.out.println("  -> Located BroadcastQueueModernStubImpl in " + entryName);
                        List<Method> methods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            if (m.getName().equals("checkApplicationAutoStart") && m.getImplementation() != null) {
                                System.out.println("    -> Patching checkApplicationAutoStart for IS_INTERNATIONAL_BUILD bypass");
                                MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());

                                int replaceIdx = -1;
                                int targetReg = 2; // default v2

                                int idx = 0;
                                for (BuilderInstruction ins : mut.getInstructions()) {
                                    if (ins instanceof BuilderInstruction21c) {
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
                                    mut.replaceInstruction(replaceIdx, new BuilderInstruction11n(Opcode.CONST_4, targetReg, 1));
                                    System.out.println("    -> Replaced Build.IS_INTERNATIONAL_BUILD with const/4 v" + targetReg + ", 1 at index " + replaceIdx);
                                    result.v4_autostart_bypass = true;
                                    result.v4_note = "BroadcastQueueModernStubImpl.checkApplicationAutoStart (IS_INTERNATIONAL_BUILD -> const/4 1)";
                                    dexModified = true;
                                } else if (hasC2dmAutoStartBypass(mut)) {
                                    // Ported ROMs often ship this gate already forced open (the IS_INTERNATIONAL_BUILD
                                    // read is gone, the C2DM action check remains). Nothing to patch, same result.
                                    System.out.println("    -> [PASS] C2DM auto-start gate is already open in this ROM (no IS_INTERNATIONAL_BUILD read)");
                                    result.v4_autostart_bypass = true;
                                    result.v4_note = "BroadcastQueueModernStubImpl.checkApplicationAutoStart (already bypassed by ROM)";
                                } else {
                                    System.err.println("    -> [WARNING] Build.IS_INTERNATIONAL_BUILD instruction not found in BroadcastQueueModernStubImpl#checkApplicationAutoStart");
                                }

                                methods.add(new ImmutableMethod(
                                    m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                    m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
                            } else {
                                methods.add(m);
                            }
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
                                // Resolve the ComponentName register from the signature instead of
                                // assuming four single-width parameters. One long or double anywhere
                                // in the list shifts every register after it, and the hook would then
                                // be handed a non-reference - in bounds, so LinkageVerifier passes it,
                                // and it only fails when ART verifies the class at load.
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
                                    if (ins instanceof BuilderInstruction21c) {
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
                                } else {
                                    System.err.println("    -> [WARNING] Build.IS_INTERNATIONAL_BUILD not found in checkRunningCompatibility");
                                }

                                methods.add(new ImmutableMethod(
                                    m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                    m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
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
                                // The hook is declared as shouldBypassFullScreenIntent(String), so the
                                // vector only holds while the last parameter really is the String pkg.
                                // Matching on name and return type alone would hand it whatever the last
                                // parameter happens to be on a ROM that reordered or extended the
                                // signature; confirm the type and skip the vector when it does not hold.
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
                                    if (ins instanceof BuilderInstruction21c) {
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
                                } else {
                                    System.err.println("    -> [WARNING] Build.IS_INTERNATIONAL_BUILD not found in checkFullScreenIntent");
                                }

                                methods.add(new ImmutableMethod(
                                    m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                    m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
                            } else {
                                methods.add(m);
                            }
                        }
                        classesList.add(new ImmutableClassDef(
                            cd.getType(), cd.getAccessFlags(), cd.getSuperclass(), cd.getInterfaces(),
                            cd.getSourceFile(), cd.getAnnotations(), cd.getFields(), methods));

                    // Vector 19: AlarmManagerServiceStubImpl.init (IS_INTERNATIONAL_BUILD -> const/4 1)
                    } else if (type.equals("Lcom/android/server/alarm/AlarmManagerServiceStubImpl;")) {
                        System.out.println("  -> Located AlarmManagerServiceStubImpl in " + entryName);
                        List<Method> methods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            if (m.getName().equals("init") && m.getImplementation() != null) {
                                System.out.println("    -> Patching AlarmManagerServiceStubImpl.init for IS_INTERNATIONAL_BUILD bypass");
                                MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());

                                int idx = 0;
                                for (BuilderInstruction ins : mut.getInstructions()) {
                                    if (ins instanceof BuilderInstruction21c) {
                                        BuilderInstruction21c refIns = (BuilderInstruction21c) ins;
                                        if (refIns.getReference() instanceof FieldReference) {
                                            FieldReference fr = (FieldReference) refIns.getReference();
                                            if (fr.getName().equals("IS_INTERNATIONAL_BUILD") && fr.getDefiningClass().contains("Build")) {
                                                mut.replaceInstruction(idx, new BuilderInstruction11n(Opcode.CONST_4, refIns.getRegisterA(), 1));
                                                result.v19_alarm_whitelist = true;
                                                result.v19_note = "AlarmManagerServiceStubImpl.init (IS_INTERNATIONAL_BUILD -> const/4 1)";
                                                dexModified = true;
                                                System.out.println("    -> Replaced Build.IS_INTERNATIONAL_BUILD with const/4 1 in init");
                                                break;
                                            }
                                        }
                                    }
                                    idx++;
                                }

                                methods.add(new ImmutableMethod(
                                    m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                    m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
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

                // Inject FcmWakeFilter and any spilled classes into designated carrier entry to prevent 64K method table overflow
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
                    File tempDex = new File(workDir, "patched_hyperos3_a16_cn_miui_" + entryName);
                    byte[] patchedBytes = null;
                    int spillAttempts = 0;

                    while (true) {
                        try {
                            final Set<ClassDef> classesSet = new LinkedHashSet<>(classesList);
                            DexFile outDexFile = new DexFile() {
                                @Override public Set<? extends ClassDef> getClasses() { return classesSet; }
                                @Override public Opcodes getOpcodes() { return Opcodes.getDefault(); }
                            };

                            DexPool.writeTo(tempDex.getAbsolutePath(), outDexFile);
                            patchedBytes = java.nio.file.Files.readAllBytes(tempDex.toPath());
                            tempDex.delete();
                            break;
                        } catch (Exception e) {
                            String fullErr = e.toString();
                            Throwable t = e.getCause();
                            while (t != null) {
                                fullErr += " " + t.toString();
                                t = t.getCause();
                            }
                            if (fullErr.contains("Unsigned short value out of range") && spillAttempts < 10 && classesList.size() > 50) {
                                spillAttempts++;
                                System.out.println("  -> [DEX-GUARD] 64K method table limit exceeded in " + entryName + " (attempt " + spillAttempts + "). Spilling tail classes to " + carrierEntryName + "...");
                                int spilledCount = 0;
                                int idx = classesList.size() - 1;
                                while (idx >= 0 && spilledCount < 30) {
                                    ClassDef candidate = classesList.get(idx);
                                    if (!isProtectedClass(candidate.getType())) {
                                        classesList.remove(idx);
                                        spilledClasses.add(candidate);
                                        spilledCount++;
                                    }
                                    idx--;
                                }
                            } else {
                                throw e;
                            }
                        }
                    }

                    replacementDexMap.put(entryName, patchedBytes);
                    System.out.println("  -> [PASS] Patched and buffered " + entryName + " (" + patchedBytes.length + " bytes)");
                }
            }

            // If carrierEntryName was a newly allocated DEX entry (not present in original JAR), synthesize it
            if (!replacementDexMap.containsKey(carrierEntryName) && (!fcmFilterClassDefs.isEmpty() || !spilledClasses.isEmpty())) {
                final Set<ClassDef> classesSet = new LinkedHashSet<>();
                classesSet.addAll(fcmFilterClassDefs);
                classesSet.addAll(spilledClasses);
                int count = spilledClasses.size();
                spilledClasses.clear();
                DexFile outDexFile = new DexFile() {
                    @Override public Set<? extends ClassDef> getClasses() { return classesSet; }
                    @Override public Opcodes getOpcodes() { return Opcodes.getDefault(); }
                };

                File tempDex = new File(workDir, "patched_hyperos3_a16_cn_miui_" + carrierEntryName);
                DexPool.writeTo(tempDex.getAbsolutePath(), outDexFile);
                byte[] patchedBytes = java.nio.file.Files.readAllBytes(tempDex.toPath());
                tempDex.delete();

                replacementDexMap.put(carrierEntryName, patchedBytes);
                System.out.println("  -> [PASS] Injected FcmWakeFilter ClassDef (" + count + " spilled classes) into carrier entry " + carrierEntryName);
            }

            // If there are still spilled classes (e.g. carrier entry itself had to spill), allocate classes(N+1).dex
            if (!spilledClasses.isEmpty()) {
                int maxDexIndex = 1;
                for (String existing : entryNames) {
                    if (existing.equals("classes.dex")) {
                        maxDexIndex = Math.max(maxDexIndex, 1);
                    } else if (existing.startsWith("classes") && existing.endsWith(".dex")) {
                        try {
                            int idx = Integer.parseInt(existing.substring(7, existing.length() - 4));
                            maxDexIndex = Math.max(maxDexIndex, idx);
                        } catch (NumberFormatException ignored) {}
                    }
                }
                for (String existing : replacementDexMap.keySet()) {
                    if (existing.startsWith("classes") && existing.endsWith(".dex")) {
                        try {
                            int idx = Integer.parseInt(existing.substring(7, existing.length() - 4));
                            maxDexIndex = Math.max(maxDexIndex, idx);
                        } catch (NumberFormatException ignored) {}
                    }
                }
                String overflowEntryName = "classes" + (maxDexIndex + 1) + ".dex";
                final Set<ClassDef> classesSet = new LinkedHashSet<>(spilledClasses);
                DexFile outDexFile = new DexFile() {
                    @Override public Set<? extends ClassDef> getClasses() { return classesSet; }
                    @Override public Opcodes getOpcodes() { return Opcodes.getDefault(); }
                };

                File tempDex = new File(workDir, "patched_hyperos3_a16_cn_miui_" + overflowEntryName);
                DexPool.writeTo(tempDex.getAbsolutePath(), outDexFile);
                byte[] patchedBytes = java.nio.file.Files.readAllBytes(tempDex.toPath());
                tempDex.delete();

                replacementDexMap.put(overflowEntryName, patchedBytes);
                System.out.println("  -> [PASS] Injected " + spilledClasses.size() + " spilled classes into newly allocated overflow entry " + overflowEntryName);
                spilledClasses.clear();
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

            System.out.println("[HyperOS 3.0 / A16 CN miui-services.jar] Repacking with 4-byte DEX alignment...");
            AlignedJarRepacker.repackJar(sourceJar, replacementDexMap, destJar);

            result.success = true;
            result.details = "Vectors 2, 3, 4, 8, 9, 17, 18, 19 successfully applied to HyperOS 3.0 A16 CN miui-services.jar";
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
            || type.equals("Lcom/android/server/am/ActivityManagerServiceImpl;")
            || type.equals("Lcom/android/server/alarm/AlarmManagerServiceStubImpl;")
            || type.equals("Lcom/android/server/am/ProcessManagerService;")
            || type.equals("Lcom/miui/server/smartpower/PolicyManager;")
            || type.equals("Lcom/android/server/am/AurogonFilterManager;")
            || type.equals("Lcom/android/server/am/FcmWakeFilter;");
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
        if (appReg < 0 || appReg >= 16 || locals < 1) {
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
        mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, appReg, stock));
        mut.addInstruction(cur++, new BuilderInstruction22c(Opcode.IGET_OBJECT, s, appReg, infoField));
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

    /** True when checkApplicationAutoStart still special-cases C2DM but no longer reads IS_INTERNATIONAL_BUILD. */
    private static boolean hasC2dmAutoStartBypass(MutableMethodImplementation mut) {
        boolean c2dm = false;
        for (BuilderInstruction ins : mut.getInstructions()) {
            if (!(ins instanceof com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction)) continue;
            Object ref = ((com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction) ins).getReference();
            if (ref instanceof FieldReference && ((FieldReference) ref).getName().equals("IS_INTERNATIONAL_BUILD")) {
                return false;
            }
            if (ref instanceof com.android.tools.smali.dexlib2.iface.reference.StringReference
                    && "com.google.android.c2dm.intent.RECEIVE".equals(
                        ((com.android.tools.smali.dexlib2.iface.reference.StringReference) ref).getString())) {
                c2dm = true;
            }
        }
        return c2dm;
    }
}
