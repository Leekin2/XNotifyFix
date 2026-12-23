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
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.Instruction;
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.WideLiteralInstruction;
import com.android.tools.smali.dexlib2.iface.reference.FieldReference;
import com.android.tools.smali.dexlib2.iface.reference.MethodReference;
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

    private static final String NOTIFY_SERVICES_HOOK = "notifyExcuteServices.run";
    private static final List<String> GREEZE_SIDE_HOOKS = Arrays.asList(
        "isRestrictBackgroundAction", "freezeProcess", "isAllowByGoogleFreeze", NOTIFY_SERVICES_HOOK);

    public static PatchResult patchMiuiServicesJar(File sourceJar, File destJar, File workDir, File patcherJar) {
        PatchResult result = new PatchResult();

        try {
            MultiDexContainer<? extends DexBackedDexFile> container =
                DexFileFactory.loadDexContainer(sourceJar, null);

            List<String> entryNames = container.getDexEntryNames();
            System.out.println("[HyperOS 3.0 / A16 CN miui-services.jar] Scanning Multi-DEX container (" + entryNames.size() + " DEX entries)...");

            for (String en : entryNames) {
                if (en != null && en.contains("/")) {
                    result.success = false;
                    result.details = "Unsupported DEX v041 multi-DEX container entry '" + en
                        + "' in miui-services.jar (fail-closed to prevent sub-DEX loss)";
                    System.err.println("  -> [FAIL] " + result.details);
                    return result;
                }
            }

            List<ClassDef> fcmFilterClassDefs = DexUtils.findClassesByPrefix(patcherJar, "Lcom/android/server/am/FcmWakeFilter;");
            if (!fcmFilterClassDefs.isEmpty()) {
                System.out.println("  -> [FOUND] Located " + fcmFilterClassDefs.size() + " FcmWakeFilter ClassDef(s) for miui-services.jar injection");
            } else {
                result.success = false;
                result.details = "FcmWakeFilter ClassDef not found in patcher engine; aborting to prevent unlinked bytecode";
                System.err.println("  -> [FAIL] " + result.details);
                return result;
            }

            String carrierEntryName = DexUtils.selectCarrierDexEntry(container);
            System.out.println("  -> [DEX-GUARD] Designated carrier entry for FcmWakeFilter: " + carrierEntryName);

            Map<String, byte[]> replacementDexMap = new HashMap<>();
            List<ClassDef> spilledClasses = new ArrayList<>();
            Map<String, Integer> spilledOriginDexIdx = new HashMap<>();
            int greezeOccurrences = 0;
            int firstGreezeDexIdx = Integer.MAX_VALUE;
            boolean firstGreezeV2 = false;
            boolean firstGreezeV3 = false;
            String firstGreezeV2Note = "";
            String firstGreezeV3Note = "";
            Map<String, Boolean> firstGreezeSideHooks = new HashMap<>(); // target present in this ROM -> hooked
            Map<String, Integer> notifyRunnableFirstDexIdx = new HashMap<>();
            Map<String, Boolean> notifyRunnableFirstHooked = new HashMap<>();
            int bqOccurrences = 0;
            int firstBqDexIdx = Integer.MAX_VALUE;
            boolean firstBqV4 = false;
            String firstBqV4Note = "";
            int aurogonOccurrences = 0;
            int firstAurogonDexIdx = Integer.MAX_VALUE;
            boolean firstAurogonV9 = false;
            String firstAurogonV9Note = "";
            boolean sawFoldCandidate = false;
            Set<String> dynamicProtectedTypes = new HashSet<>();

            // Pre-scan structural references, max safe DEX API, and duplicate class types across entries.
            int maxEntryApi = 0;
            Set<String> preSeenTypes = new HashSet<>();
            Set<String> duplicateTypes = new HashSet<>();
            boolean hasRunningProcNameField = false;
            boolean hasRunningProcPkgListField = false;
            MethodReference greezeGetPkgFromUidRef = null;
            for (String entryName : entryNames) {
                MultiDexContainer.DexEntry<? extends DexBackedDexFile> preEntry = container.getEntry(entryName);
                if (preEntry == null) continue;
                DexBackedDexFile preDex = preEntry.getDexFile();
                if (preDex.getOpcodes() != null) {
                    maxEntryApi = Math.max(maxEntryApi, preDex.getOpcodes().api);
                }
                for (ClassDef cd : preDex.getClasses()) {
                    String t = cd.getType();
                    if (!DexUtils.isFcmWakeFilterType(t) && !preSeenTypes.add(t)) {
                        duplicateTypes.add(t);
                    }
                    if ("Lcom/miui/server/greeze/RunningProcess;".equals(t)) {
                        for (Field f : cd.getFields()) {
                            if (AccessFlags.STATIC.isSet(f.getAccessFlags())) continue;
                            if ("processName".equals(f.getName()) && "Ljava/lang/String;".equals(f.getType())) {
                                hasRunningProcNameField = true;
                            } else if ("pkgList".equals(f.getName()) && "[Ljava/lang/String;".equals(f.getType())) {
                                hasRunningProcPkgListField = true;
                            }
                        }
                    } else if ("Lcom/miui/server/greeze/GreezeManagerService;".equals(t) && greezeGetPkgFromUidRef == null) {
                        for (Method gm : cd.getMethods()) {
                            List<? extends CharSequence> gp = gm.getParameterTypes();
                            if ("getPackageNameFromUid".equals(gm.getName())
                                    && "Ljava/lang/String;".equals(gm.getReturnType())
                                    && !AccessFlags.STATIC.isSet(gm.getAccessFlags())
                                    && gp.size() == 1 && "I".equals(gp.get(0).toString())) {
                                greezeGetPkgFromUidRef = new ImmutableMethodReference(
                                    "Lcom/miui/server/greeze/GreezeManagerService;", "getPackageNameFromUid",
                                    Collections.singletonList("I"), "Ljava/lang/String;");
                                break;
                            }
                        }
                    }
                }
            }
            int safeDetectedApi = Math.min(34, Math.max(29, maxEntryApi));
            Opcodes detectedOpcodes = Opcodes.forApi(safeDetectedApi);

            // Process entries in ascending DEX index order, with carrierEntryName last so spilled classes land cleanly.
            List<String> orderedEntryNames = new ArrayList<>(entryNames);
            orderedEntryNames.sort(Comparator.comparingInt(DexUtils::parseDexIndex));
            if (orderedEntryNames.remove(carrierEntryName)) {
                orderedEntryNames.add(carrierEntryName);
            }

            for (String entryName : orderedEntryNames) {
                MultiDexContainer.DexEntry<? extends DexBackedDexFile> dexEntry = container.getEntry(entryName);
                if (dexEntry == null) continue;
                DexBackedDexFile dexFile = dexEntry.getDexFile();
                Opcodes rawEntryOpcodes = DexUtils.resolveOpcodes(dexFile, detectedOpcodes);
                int entryApi = rawEntryOpcodes != null ? rawEntryOpcodes.api : safeDetectedApi;
                int safeEntryApi = entryName.equals(carrierEntryName)
                    ? Math.min(34, Math.max(safeDetectedApi, entryApi))
                    : Math.min(34, Math.max(29, entryApi));
                Opcodes entryOpcodes = Opcodes.forApi(safeEntryApi);
                int curEntryDexIdx = DexUtils.parseDexIndex(entryName);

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
                        int curDexIdx = curEntryDexIdx;
                        if (greezeOccurrences > 1) {
                            System.out.println("  -> [WARNING] Duplicate GreezeManagerService found in " + entryName
                                + " (ported ROM shadowing risk; ART loads lowest-index DEX first)");
                        } else {
                            System.out.println("  -> Located GreezeManagerService in " + entryName);
                        }
                        boolean classV2 = false;
                        boolean classV3 = false;
                        String classV2Note = "";
                        String classV3Note = "";
                        Map<String, Boolean> classSideHooks = new HashMap<>();
                        for (Method m : cd.getMethods()) {
                            if (GREEZE_SIDE_HOOKS.contains(m.getName())) classSideHooks.put(m.getName(), false);
                        }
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
                                classV3Note = "GreezeManagerService.triggerGMSLimitAction -> return-void";
                                result.v3_note = classV3Note;
                                dexModified = true;
                            } else if (m.getName().equals("isAllowBroadcast") && m.getImplementation() != null) {
                                int paramCount = m.getParameterTypes().size();
                                // Expected non-static (int callingUid, String callerPkg, int calleeUid, String calleePkg, String action)Z.
                                // Validate full signature, non-static flag, return type, and locals >= 2 before hooking.
                                boolean returnOk = m.getReturnType().equals("Z") || m.getReturnType().equals("I");
                                boolean sigOk = paramCount == 5
                                    && returnOk
                                    && !AccessFlags.STATIC.isSet(m.getAccessFlags())
                                    && DexUtils.paramTypeIs(m, 0, "I")
                                    && DexUtils.paramTypeIs(m, 1, "Ljava/lang/String;")
                                    && DexUtils.paramTypeIs(m, 2, "I")
                                    && DexUtils.paramTypeIs(m, 3, "Ljava/lang/String;")
                                    && DexUtils.paramTypeIs(m, 4, "Ljava/lang/String;")
                                    && m.getImplementation().getRegisterCount() - DexUtils.paramRegCount(m) >= 2;
                                if (paramCount == 5 && !sigOk) {
                                    System.err.println("    -> [SKIP] GreezeManagerService.isAllowBroadcast has an unexpected signature/frame");
                                }
                                if (sigOk && methodCallsFcmWakeFilter(m, "checkGreezeBroadcastAllow")) {
                                    System.out.println("    -> [PASS] GreezeManagerService.isAllowBroadcast already hooked with FcmWakeFilter (idempotent skip)");
                                    methods.add(m);
                                    result.v2_screenoff_thaw = true;
                                    classV2 = true;
                                    classV2Note = "GreezeManagerService.isAllowBroadcast (Screen-OFF C2DM Thaw)";
                                    result.v2_note = classV2Note;
                                } else if (sigOk) {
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
                                    classV2Note = "GreezeManagerService.isAllowBroadcast (Screen-OFF C2DM Thaw)";
                                    result.v2_note = classV2Note;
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
                            } else if (m.getName().equals("isRestrictBackgroundAction") && m.getImplementation() != null) {
                                if (methodCallsFcmWakeFilter(m, "shouldThawBackgroundAction")) {
                                    classSideHooks.put(m.getName(), true);
                                    methods.add(m);
                                } else {
                                    Method patchedBg = hookIsRestrictBackgroundAction(m);
                                    if (patchedBg != null) {
                                        classSideHooks.put(m.getName(), true);
                                        methods.add(patchedBg);
                                        dexModified = true;
                                        System.out.println("    -> [PASS] Hooked GreezeManagerService.isRestrictBackgroundAction (screen-off GMS/wake-grace thaw)");
                                    } else {
                                        methods.add(m);
                                    }
                                }
                            } else if (m.getName().equals("freezeProcess") && hasRunningProcNameField && m.getImplementation() != null) {
                                if (methodCallsFcmWakeFilter(m, "shouldShieldProcessFromFreeze", "shouldShieldFromFreeze")) {
                                    classSideHooks.put(m.getName(), true);
                                    methods.add(m);
                                } else {
                                    Method patchedFp = hookFreezeProcess(m, hasRunningProcPkgListField);
                                    if (patchedFp != null) {
                                        classSideHooks.put(m.getName(), true);
                                        methods.add(patchedFp);
                                        dexModified = true;
                                        System.out.println("    -> [PASS] Hooked GreezeManagerService.freezeProcess (GMS/wake-grace freeze shield for freezePids"
                                            + (hasRunningProcPkgListField ? ", processName+pkgList" : ", processName") + ")");
                                    } else {
                                        methods.add(m);
                                    }
                                }
                            } else if (m.getName().equals("isAllowByGoogleFreeze") && m.getImplementation() != null) {
                                if (methodCallsFcmWakeFilter(m, "shouldShieldFromFreeze")) {
                                    classSideHooks.put(m.getName(), true);
                                    methods.add(m);
                                } else {
                                    Method patchedGf = hookIsAllowByGoogleFreeze(m, greezeGetPkgFromUidRef);
                                    if (patchedGf != null) {
                                        classSideHooks.put(m.getName(), true);
                                        methods.add(patchedGf);
                                        dexModified = true;
                                        System.out.println("    -> [PASS] Hooked GreezeManagerService.isAllowByGoogleFreeze (prevent bypassing V2 isAllowBroadcast)");
                                    } else {
                                        methods.add(m);
                                    }
                                }
                            } else {
                                methods.add(m);
                            }
                        }
                        if (curDexIdx < firstGreezeDexIdx) {
                            firstGreezeDexIdx = curDexIdx;
                            firstGreezeV2 = classV2;
                            firstGreezeV3 = classV3;
                            firstGreezeV2Note = classV2Note;
                            firstGreezeV3Note = classV3Note;
                            firstGreezeSideHooks = classSideHooks;
                        }
                        classesList.add(new ImmutableClassDef(
                            cd.getType(), cd.getAccessFlags(), cd.getSuperclass(), cd.getInterfaces(),
                            cd.getSourceFile(), cd.getAnnotations(), cd.getFields(), methods));

                    // Screen-OFF service execution thaw (notifyExcuteServices Runnable inner class, e.g. GreezeManagerService$21)
                    } else if (type.startsWith("Lcom/miui/server/greeze/GreezeManagerService$") && greezeGetPkgFromUidRef != null) {
                        boolean innerModified = false;
                        boolean runnableIsTarget = false;
                        boolean runnableHooked = false;
                        List<Method> methods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            if (m.getName().equals("run") && "V".equals(m.getReturnType())
                                    && m.getParameterTypes().isEmpty() && m.getImplementation() != null) {
                                runnableIsTarget = callsMethodNamed(m, "updateScreenOffLimitUid") && callsMethodNamed(m, "thawUid");
                                if (methodCallsFcmWakeFilter(m, "shouldShieldFromFreeze")) {
                                    runnableHooked = true;
                                    methods.add(m);
                                } else {
                                    Method patchedRun = hookNotifyExcuteServicesRunnable(m, greezeGetPkgFromUidRef);
                                    if (patchedRun != null) {
                                        methods.add(patchedRun);
                                        runnableHooked = true;
                                        innerModified = true;
                                        dexModified = true;
                                        dynamicProtectedTypes.add(type);
                                        System.out.println("    -> [PASS] Hooked " + type + ".run (screen-off service thaw for wake-grace apps)");
                                    } else {
                                        methods.add(m);
                                    }
                                }
                            } else {
                                methods.add(m);
                            }
                        }
                        if (runnableIsTarget) {
                            int prevIdx = notifyRunnableFirstDexIdx.getOrDefault(type, Integer.MAX_VALUE);
                            if (curEntryDexIdx < prevIdx) {
                                notifyRunnableFirstDexIdx.put(type, curEntryDexIdx);
                                notifyRunnableFirstHooked.put(type, runnableHooked);
                            }
                        }
                        if (innerModified) {
                            classesList.add(new ImmutableClassDef(
                                cd.getType(), cd.getAccessFlags(), cd.getSuperclass(), cd.getInterfaces(),
                                cd.getSourceFile(), cd.getAnnotations(), cd.getFields(), methods));
                        } else {
                            classesList.add(cd);
                        }

                    // Vector 8: PolicyManager (PRESERVED: CN_MODEL remains true to maintain handleCpuHighLoad & FloatWindowScene)
                    } else if (type.equals("Lcom/miui/server/greeze/PolicyManager;")) {
                        System.out.println("  -> Skipping PolicyManager.CN_MODEL modification (preserving native China ROM scheduling)");
                        classesList.add(cd);

                    // Vector 9: AurogonFilterManager (Signal CANNOT_FREEZE for GMS)
                    } else if (type.equals("Lcom/miui/server/greeze/AurogonFilterManager;")) {
                        aurogonOccurrences++;
                        int curDexIdx = curEntryDexIdx;
                        if (aurogonOccurrences > 1) {
                            System.out.println("  -> [WARNING] Duplicate AurogonFilterManager found in " + entryName
                                + " (ported ROM shadowing risk; ART loads lowest-index DEX first)");
                        } else {
                            System.out.println("  -> Located AurogonFilterManager in " + entryName);
                        }
                        boolean classV9 = false;
                        String classV9Note = "";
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
                            if (isTargetFilter && methodCallsFcmWakeFilter(m, "shouldShieldFromFreeze")) {
                                System.out.println("    -> [PASS] AurogonFilterManager.filter already hooked with FcmWakeFilter (idempotent skip)");
                                classV9 = true;
                                classV9Note = "AurogonFilterManager.filter: FcmWakeFilter.shouldShieldFromFreeze (GMS + 15s Wake Grace, reason 64)";
                                result.v9_aurogon_filter = true;
                                result.v9_note = classV9Note;
                                methods.add(m);
                            } else if (isTargetFilter) {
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
                                // (pkgName, policy) are consecutive parameter registers: the filter needs the policy mask to
                                // tell PolicyMaker's one-shot NO_RESTRICT query from the queries the scheduler retries.
                                ImmutableMethodReference shieldRef = new ImmutableMethodReference(
                                    "Lcom/android/server/am/FcmWakeFilter;", "shouldShieldFromFreeze",
                                    Arrays.asList("Ljava/lang/String;", "I"), "Z");
                                int cur = 0;
                                mut.addInstruction(cur++, new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, p2, 2, shieldRef));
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
                                classV9 = true;
                                classV9Note = "AurogonFilterManager.filter: FcmWakeFilter.shouldShieldFromFreeze (GMS + 15s Wake Grace, reason 64)";
                                result.v9_aurogon_filter = true;
                                result.v9_note = classV9Note;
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
                        if (curDexIdx < firstAurogonDexIdx) {
                            firstAurogonDexIdx = curDexIdx;
                            firstAurogonV9 = classV9;
                            firstAurogonV9Note = classV9Note;
                        }
                        classesList.add(new ImmutableClassDef(
                            cd.getType(), cd.getAccessFlags(), cd.getSuperclass(), cd.getInterfaces(),
                            cd.getSourceFile(), cd.getAnnotations(), cd.getFields(), methods));

                    // Vector 4: BroadcastQueueModernStubImpl.checkApplicationAutoStart -> IS_INTERNATIONAL_BUILD = 1
                    } else if (type.equals("Lcom/android/server/am/BroadcastQueueModernStubImpl;")) {
                        bqOccurrences++;
                        int curDexIdx = curEntryDexIdx;
                        if (bqOccurrences > 1) {
                            System.out.println("  -> [WARNING] Duplicate BroadcastQueueModernStubImpl found in " + entryName
                                + " (ported ROM shadowing risk; ART loads lowest-index DEX first)");
                        } else {
                            System.out.println("  -> Located BroadcastQueueModernStubImpl in " + entryName);
                        }
                        boolean classV4 = false;
                        String classV4Note = "";
                        List<Method> methods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            if (m.getName().equals("checkApplicationAutoStart") && m.getImplementation() != null) {
                                if (methodCallsFcmWakeFilter(m, "shouldAllowC2dmAutoStart")
                                        && !methodReadsIsInternationalBuild(m)) {
                                    System.out.println("    -> [PASS] BroadcastQueueModernStubImpl.checkApplicationAutoStart already hooked with FcmWakeFilter (idempotent skip)");
                                    methods.add(m);
                                    result.v4_autostart_bypass = true;
                                    classV4 = true;
                                    classV4Note = "BroadcastQueueModernStubImpl.checkApplicationAutoStart (FcmWakeFilter RECEIVE+REGISTRATION)";
                                    result.v4_note = classV4Note;
                                    continue;
                                }
                                System.out.println("    -> Patching checkApplicationAutoStart for C2DM RECEIVE+REGISTRATION AutoStart bypass");
                                String[] v4NoteHolder = new String[1];
                                Method patchedV4 = DexUtils.patchCheckApplicationAutoStart(m, "BroadcastQueueModernStubImpl", v4NoteHolder);
                                if (patchedV4 != null) {
                                    methods.add(patchedV4);
                                    result.v4_autostart_bypass = true;
                                    classV4 = true;
                                    classV4Note = v4NoteHolder[0] != null ? v4NoteHolder[0] : "BroadcastQueueModernStubImpl.checkApplicationAutoStart";
                                    result.v4_note = classV4Note;
                                    if (patchedV4 != m) {
                                        dexModified = true;
                                    }
                                } else {
                                    System.err.println("    -> [WARNING] checkApplicationAutoStart hook targets not found in BroadcastQueueModernStubImpl");
                                    methods.add(m);
                                }
                            } else {
                                methods.add(m);
                            }
                        }
                        if (curDexIdx < firstBqDexIdx) {
                            firstBqDexIdx = curDexIdx;
                            firstBqV4 = classV4;
                            firstBqV4Note = classV4Note;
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
                                List<? extends CharSequence> params = m.getParameterTypes();
                                int pkgIdx = -1;
                                int strCount = 0;
                                for (int pi = 0; pi < params.size(); pi++) {
                                    if ("Ljava/lang/String;".equals(params.get(pi).toString())) {
                                        pkgIdx = pi;
                                        strCount++;
                                    }
                                }
                                int pkgReg = (strCount == 1) ? DexUtils.paramRegister(m, totalRegs, pkgIdx) : -1;
                                if (strCount != 1 || pkgReg == -1) {
                                    System.err.println("    -> [SKIP] checkFullScreenIntent must have exactly one String parameter" + params);
                                    methods.add(m);
                                    continue;
                                }

                                List<BuilderInstruction> insns = mut.getInstructions();
                                List<int[]> safeSites = new ArrayList<>();
                                int totalIntlSites = 0;
                                for (int idx = 0; idx < insns.size(); idx++) {
                                    BuilderInstruction ins = insns.get(idx);
                                    if (ins instanceof BuilderInstruction21c && ins.getOpcode() == Opcode.SGET_BOOLEAN) {
                                        BuilderInstruction21c refIns = (BuilderInstruction21c) ins;
                                        if (refIns.getReference() instanceof FieldReference) {
                                            FieldReference fr = (FieldReference) refIns.getReference();
                                            if (fr.getName().equals("IS_INTERNATIONAL_BUILD") && fr.getDefiningClass().contains("Build")) {
                                                totalIntlSites++;
                                                int targetReg = refIns.getRegisterA();
                                                if (targetReg >= 0 && targetReg < 256
                                                        && targetReg != pkgReg
                                                        && !DexUtils.isInsideTryBlock(mut, idx)
                                                        && DexUtils.isRegisterUnmodifiedBefore(mut, pkgReg, idx)) {
                                                    safeSites.add(new int[] { idx, targetReg });
                                                }
                                            }
                                        }
                                    }
                                }

                                if (totalIntlSites == 0 && methodCallsFcmWakeFilter(m, "shouldBypassFullScreenIntent")) {
                                    result.v18_fullscreen_intent = true;
                                    result.v18_note = "NotificationManagerServiceImpl.checkFullScreenIntent (Filter-Mode Hook)";
                                    methods.add(m);
                                } else if (!safeSites.isEmpty()) {
                                    ImmutableMethodReference hookRef = new ImmutableMethodReference(
                                        "Lcom/android/server/am/FcmWakeFilter;", "shouldBypassFullScreenIntent",
                                        Collections.singletonList("Ljava/lang/String;"), "Z");
                                    // Apply in reverse index order so earlier site indices stay valid.
                                    for (int si = safeSites.size() - 1; si >= 0; si--) {
                                        int replaceIdx = safeSites.get(si)[0];
                                        int targetReg = safeSites.get(si)[1];
                                        mut.replaceInstruction(replaceIdx, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, targetReg, pkgReg));
                                        mut.addInstruction(replaceIdx + 1, new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, targetReg, 1, hookRef));
                                        mut.addInstruction(replaceIdx + 2, new BuilderInstruction11x(Opcode.MOVE_RESULT, targetReg));
                                    }
                                    if (safeSites.size() < totalIntlSites) {
                                        System.err.println("    -> [WARNING] Patched " + safeSites.size() + "/" + totalIntlSites
                                            + " Build.IS_INTERNATIONAL_BUILD site(s) in checkFullScreenIntent (skipped unsafe try/register sites)");
                                    }

                                    result.v18_fullscreen_intent = true;
                                    result.v18_note = "NotificationManagerServiceImpl.checkFullScreenIntent (Filter-Mode Hook)";
                                    dexModified = true;
                                    System.out.println("    -> [PASS] Hooked checkFullScreenIntent with FcmWakeFilter.shouldBypassFullScreenIntent ("
                                        + safeSites.size() + " site(s))");
                                    methods.add(new ImmutableMethod(
                                        m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                        m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
                                } else {
                                    System.err.println("    -> [WARNING] Safe Build.IS_INTERNATIONAL_BUILD site not found or pkgReg modified in checkFullScreenIntent"
                                        + " (sites=" + totalIntlSites + ", safe=" + safeSites.size() + ", pkgReg=v" + pkgReg + ")");
                                    methods.add(m);
                                }
                            } else if (m.getName().equals("shouldSkipFrequentlyVib") && "Z".equals(m.getReturnType())
                                    && m.getImplementation() != null) {
                                if (methodCallsFcmWakeFilter(m, "shouldBypassAlertRateLimit")) {
                                    methods.add(m);
                                    result.v14_playsound_unthrottle = true;
                                    result.v14_note = "NotificationManagerServiceImpl.shouldSkipFrequentlyVib (15s VibRateLimiter)";
                                } else {
                                    Method patchedVib = hookShouldSkipFrequentlyVib(m);
                                    if (patchedVib != null) {
                                        methods.add(patchedVib);
                                        result.v14_playsound_unthrottle = true;
                                        result.v14_note = "NotificationManagerServiceImpl.shouldSkipFrequentlyVib (15s VibRateLimiter)";
                                        dexModified = true;
                                        System.out.println("    -> [PASS] Hooked NotificationManagerServiceImpl.shouldSkipFrequentlyVib (15s VibRateLimiter unthrottle)");
                                    } else {
                                        methods.add(m);
                                    }
                                }
                            } else if (isUnfoldTarget(m)) {
                                sawFoldCandidate = true;
                                if (methodCallsFcmWakeFilter(m, "shouldPreventFold")) {
                                    methods.add(m);
                                    result.v21_unfold_notif = true;
                                    result.v21_note = appendFoldNote(result.v21_note, "NotificationManagerServiceImpl." + m.getName());
                                } else {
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
                            if (isFold && methodCallsFcmWakeFilter(m, "shouldPreventFold")) {
                                methods.add(m);
                                result.v21_unfold_notif = true;
                                result.v21_note = appendFoldNote(result.v21_note, "NotificationFilterHelper." + m.getName());
                                continue;
                            }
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

                    // Vector 19: AlarmManagerServiceStubImpl (Global Whitelist + GMS/Wake-Grace SSRU/Whetstone/Align/Adjust Protection)
                    } else if (type.equals("Lcom/android/server/alarm/AlarmManagerServiceStubImpl;")) {
                        System.out.println("  -> Located AlarmManagerServiceStubImpl in " + entryName);
                        FieldReference alarmPkgField = findAlarmPackageField(cd);
                        Set<String> v19Hooks = new LinkedHashSet<>();
                        List<Method> methods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            if (m.getName().equals("init") && m.getImplementation() != null) {
                                System.out.println("    -> Patching AlarmManagerServiceStubImpl.init for IS_INTERNATIONAL_BUILD bypass");
                                MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());

                                List<BuilderInstruction> initInsns = mut.getInstructions();
                                List<int[]> intlSites = new ArrayList<>();
                                for (int idx = 0; idx < initInsns.size(); idx++) {
                                    BuilderInstruction ins = initInsns.get(idx);
                                    if (ins instanceof BuilderInstruction21c && ins.getOpcode() == Opcode.SGET_BOOLEAN) {
                                        BuilderInstruction21c refIns = (BuilderInstruction21c) ins;
                                        if (refIns.getReference() instanceof FieldReference) {
                                            FieldReference fr = (FieldReference) refIns.getReference();
                                            if (fr.getName().equals("IS_INTERNATIONAL_BUILD") && fr.getDefiningClass().contains("Build")) {
                                                intlSites.add(new int[] { idx, refIns.getRegisterA() });
                                            }
                                        }
                                    }
                                }

                                if (!intlSites.isEmpty()) {
                                    for (int[] site : intlSites) {
                                        int siteIdx = site[0];
                                        int targetReg = site[1];
                                        mut.replaceInstruction(siteIdx, targetReg < 16
                                            ? new BuilderInstruction11n(Opcode.CONST_4, targetReg, 1)
                                            : new BuilderInstruction21s(Opcode.CONST_16, targetReg, 1));
                                        System.out.println("    -> Replaced Build.IS_INTERNATIONAL_BUILD with const v" + targetReg + ", 1 in init (idx=" + siteIdx + ")");
                                    }
                                    v19Hooks.add("init");
                                    dexModified = true;
                                    methods.add(new ImmutableMethod(
                                        m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                        m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
                                } else {
                                    methods.add(m);
                                }
                            } else if (alarmPkgField != null && m.getImplementation() != null
                                    && (m.getName().equals("isExemptFromSsru")
                                        || m.getName().equals("checkAlarmIsAllowedSend")
                                        || m.getName().equals("alignAlarmLocked")
                                        || m.getName().equals("adjustAlarmLocked"))) {
                                if (methodCallsFcmWakeFilter(m, "shouldExemptAlarm")) {
                                    methods.add(m);
                                    v19Hooks.add(m.getName());
                                } else {
                                    boolean returnOnExempt = m.getName().equals("isExemptFromSsru")
                                        || m.getName().equals("checkAlarmIsAllowedSend");
                                    // adjustAlarmLocked both applies the +72 h screen-off deferral and takes it back when the
                                    // screen turns on; an early "return false" also blocked the take-back.
                                    Method patchedAlarm = m.getName().equals("adjustAlarmLocked")
                                        ? hookAdjustAlarmDeferral(m, alarmPkgField) : null;
                                    if (patchedAlarm == null) {
                                        patchedAlarm = hookAlarmExempt(m, alarmPkgField, returnOnExempt);
                                    }
                                    if (patchedAlarm != null) {
                                        methods.add(patchedAlarm);
                                        v19Hooks.add(m.getName());
                                        dexModified = true;
                                        System.out.println("    -> [PASS] Hooked AlarmManagerServiceStubImpl." + m.getName()
                                            + " (GMS/wake-grace -> return " + returnOnExempt + ")");
                                    } else {
                                        methods.add(m);
                                    }
                                }
                            } else {
                                methods.add(m);
                            }
                        }
                        List<String> v19Expected = Arrays.asList(
                            "init", "isExemptFromSsru", "checkAlarmIsAllowedSend", "alignAlarmLocked", "adjustAlarmLocked");
                        List<String> v19Missing = new ArrayList<>();
                        for (String target : v19Expected) {
                            if (!v19Hooks.contains(target)) {
                                v19Missing.add(target);
                            }
                        }
                        boolean alarmHooked = v19Hooks.size() > (v19Hooks.contains("init") ? 1 : 0);
                        String v19Failed = v19Missing.isEmpty() ? "" : "; not hooked: " + String.join(", ", v19Missing);
                        if (!v19Missing.isEmpty()) {
                            System.err.println("    -> [WARNING] AlarmManagerServiceStubImpl" + v19Failed + " (ROM code changed?)");
                        }
                        if (alarmHooked || !result.v19_alarm_whitelist) {
                            // The init switch alone does not protect any alarm, so it is reported but not counted.
                            result.v19_alarm_whitelist = alarmHooked;
                            result.v19_note = "AlarmManagerServiceStubImpl"
                                + (alarmHooked ? " (" + String.join(", ", v19Hooks) + ")" : v19Hooks.isEmpty() ? "" : " (init only)")
                                + v19Failed;
                        }
                        classesList.add(new ImmutableClassDef(
                            cd.getType(), cd.getAccessFlags(), cd.getSuperclass(), cd.getInterfaces(),
                            cd.getSourceFile(), cd.getAnnotations(), cd.getFields(), methods));

                    // Vector 20: ProcessManagerService.isForceStopEnable (keep notifications on recents clean)
                    } else if (type.equals("Lcom/android/server/am/ProcessManagerService;")) {
                        System.out.println("  -> Located ProcessManagerService in " + entryName);
                        List<Method> methods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            if (isForceStopEnableTarget(m) && methodCallsFcmWakeFilter(m, "shouldKeepNotificationsOnClean")) {
                                methods.add(m);
                                result.v20_keep_notifications = true;
                                result.v20_note = "ProcessManagerService.isForceStopEnable (kill instead of force-stop for kept apps)";
                                continue;
                            }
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
                        mergeSpilledWithPriority(classesList, curEntryDexIdx, spilledClasses, spilledOriginDexIdx);
                        dexModified = true;
                        System.out.println("  -> [PASS] Injected " + spilledClasses.size() + " spilled classes into carrier entry " + entryName);
                        spilledClasses.clear();
                    }
                }

                if (dexModified) {
                    int prevSpillSize = spilledClasses.size();
                    byte[] patchedBytes = DexUtils.writeDexWithSpill(
                        workDir, "patched_hyperos3_a16_cn_miui_", entryName, carrierEntryName,
                        classesList, spilledClasses, entryOpcodes,
                        t -> isProtectedClass(t) || dynamicProtectedTypes.contains(t) || duplicateTypes.contains(t));
                    for (int si = prevSpillSize; si < spilledClasses.size(); si++) {
                        spilledOriginDexIdx.putIfAbsent(spilledClasses.get(si).getType(), curEntryDexIdx);
                    }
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
                    carrierClasses, carrierEntryName, detectedOpcodes,
                    t -> isProtectedClass(t) || dynamicProtectedTypes.contains(t) || duplicateTypes.contains(t));
            }

            // If there are still spilled classes (e.g. carrier entry itself had to spill), split across overflow DEXs safely
            if (!spilledClasses.isEmpty()) {
                DexUtils.writeOverflowDexes(
                    workDir, "patched_hyperos3_a16_cn_miui_", entryNames, replacementDexMap,
                    spilledClasses, null, detectedOpcodes,
                    t -> isProtectedClass(t) || dynamicProtectedTypes.contains(t) || duplicateTypes.contains(t));
            }

            if (firstGreezeDexIdx != Integer.MAX_VALUE) {
                result.v2_screenoff_thaw = firstGreezeV2;
                result.v2_note = firstGreezeV2 ? firstGreezeV2Note : "";
                result.v3_gms_quickfreeze = firstGreezeV3;
                result.v3_note = firstGreezeV3 ? firstGreezeV3Note : "";
                if (result.v2_screenoff_thaw) {
                    if (!notifyRunnableFirstHooked.isEmpty()) {
                        firstGreezeSideHooks.put(NOTIFY_SERVICES_HOOK, notifyRunnableFirstHooked.containsValue(true));
                    }
                    List<String> applied = new ArrayList<>();
                    List<String> absent = new ArrayList<>();
                    List<String> failed = new ArrayList<>();
                    for (String hook : GREEZE_SIDE_HOOKS) {
                        Boolean hooked = firstGreezeSideHooks.get(hook);
                        (hooked == null ? absent : hooked ? applied : failed).add(hook);
                    }
                    if (!applied.isEmpty()) result.v2_note += " + " + String.join(", ", applied);
                    if (!absent.isEmpty()) result.v2_note += "; not in this ROM: " + String.join(", ", absent);
                    if (!failed.isEmpty()) {
                        result.v2_note += "; not hooked: " + String.join(", ", failed);
                        System.err.println("    -> [WARNING] Greeze side hook(s) not applied: " + String.join(", ", failed) + " (ROM code changed?)");
                    }
                }
            }
            if (firstBqDexIdx != Integer.MAX_VALUE) {
                result.v4_autostart_bypass = firstBqV4;
                result.v4_note = firstBqV4 ? firstBqV4Note : "";
            }
            if (firstAurogonDexIdx != Integer.MAX_VALUE) {
                result.v9_aurogon_filter = firstAurogonV9;
                result.v9_note = firstAurogonV9 ? firstAurogonV9Note : "";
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
            if (result.v14_playsound_unthrottle) applied.add("14");
            if (result.v18_fullscreen_intent) applied.add("18");
            if (result.v19_alarm_whitelist) applied.add("19");
            if (result.v20_keep_notifications) applied.add("20");
            if (result.v21_unfold_notif) applied.add("21");

            if (!result.v21_unfold_notif && (result.v21_note == null || result.v21_note.isEmpty())) {
                result.v21_note = sawFoldCandidate
                    ? "Fold method signature unsupported"
                    : "N/A in framework (managed via MiuiSystemUI NotificationProvider)";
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

    private static boolean methodCallsFcmWakeFilter(Method m, String... methodNames) {
        if (m == null || m.getImplementation() == null) return false;
        for (Instruction ins : m.getImplementation().getInstructions()) {
            if (!(ins instanceof ReferenceInstruction)) continue;
            Reference ref = ((ReferenceInstruction) ins).getReference();
            if (!(ref instanceof MethodReference)) continue;
            MethodReference mr = (MethodReference) ref;
            if (!"Lcom/android/server/am/FcmWakeFilter;".equals(mr.getDefiningClass())) continue;
            if (methodNames == null || methodNames.length == 0) return true;
            for (String name : methodNames) {
                if (name.equals(mr.getName())) return true;
            }
        }
        return false;
    }

    private static boolean callsMethodNamed(Method m, String name) {
        for (Instruction ins : m.getImplementation().getInstructions()) {
            if (!(ins instanceof ReferenceInstruction)) continue;
            Reference ref = ((ReferenceInstruction) ins).getReference();
            if (ref instanceof MethodReference && name.equals(((MethodReference) ref).getName())) return true;
        }
        return false;
    }

    private static boolean methodReadsIsInternationalBuild(Method m) {
        if (m == null || m.getImplementation() == null) return false;
        for (Instruction ins : m.getImplementation().getInstructions()) {
            if (!(ins instanceof ReferenceInstruction)) continue;
            Reference ref = ((ReferenceInstruction) ins).getReference();
            if (ref instanceof FieldReference) {
                FieldReference fr = (FieldReference) ref;
                if ("IS_INTERNATIONAL_BUILD".equals(fr.getName()) && fr.getDefiningClass().contains("Build")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void mergeSpilledWithPriority(List<ClassDef> carrierClasses,
                                                 int carrierDexIdx,
                                                 List<ClassDef> spilledClasses,
                                                 Map<String, Integer> spilledOriginDexIdx) {
        Map<String, Integer> existingIndex = new HashMap<>();
        for (int i = 0; i < carrierClasses.size(); i++) {
            existingIndex.putIfAbsent(carrierClasses.get(i).getType(), i);
        }
        for (ClassDef sc : spilledClasses) {
            String t = sc.getType();
            Integer idx = existingIndex.get(t);
            if (idx == null) {
                existingIndex.put(t, carrierClasses.size());
                carrierClasses.add(sc);
            } else {
                int originIdx = spilledOriginDexIdx.getOrDefault(t, Integer.MAX_VALUE);
                if (originIdx < carrierDexIdx) {
                    carrierClasses.set(idx, sc);
                }
            }
        }
    }

    private static boolean isProtectedClass(String type) {
        return type.equals("Lcom/miui/server/greeze/GreezeManagerService;")
            || type.equals("Lcom/android/server/am/BroadcastQueueModernStubImpl;")
            || type.equals("Lcom/android/server/am/BroadcastQueueImpl;")
            || type.equals("Lcom/android/server/notification/NotificationManagerServiceImpl;")
            || type.equals("Lcom/android/server/notification/NotificationFilterHelper;")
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

    /**
     * Prepends an UNTHROTTLE_ALERT check to NotificationManagerServiceImpl.shouldSkipFrequentlyVib:
     *   if (record != null && record.getSbn() != null
     *           && FcmWakeFilter.shouldBypassAlertRateLimit(record.getSbn().getPackageName())) return false;
     * Only lifts the 15-second VibRateLimiter throttle; Silent mode, DND, and user vibration
     * permission are checked earlier in isDeniedPlayVibration and remain 100% respected.
     */
    private static Method hookShouldSkipFrequentlyVib(Method m) {
        if (!"Z".equals(m.getReturnType()) || m.getImplementation() == null) return null;
        int recIdx = -1;
        List<? extends CharSequence> params = m.getParameterTypes();
        for (int i = 0; i < params.size(); i++) {
            if ("Lcom/android/server/notification/NotificationRecord;".equals(params.get(i).toString())) {
                recIdx = i;
                break;
            }
        }
        if (recIdx < 0) return null;
        MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
        int totalRegs = mut.getRegisterCount();
        int locals = totalRegs - DexUtils.paramRegCount(m);
        int recReg = DexUtils.paramRegister(m, totalRegs, recIdx);
        if (locals < 1 || recReg < 0 || DexUtils.isInsideTryBlock(mut, 0)) {
            return null;
        }
        ImmutableMethodReference getSbnRef = new ImmutableMethodReference(
            "Lcom/android/server/notification/NotificationRecord;", "getSbn",
            Collections.emptyList(), "Landroid/service/notification/StatusBarNotification;");
        ImmutableMethodReference getPkgRef = new ImmutableMethodReference(
            "Landroid/service/notification/StatusBarNotification;", "getPackageName",
            Collections.emptyList(), "Ljava/lang/String;");
        ImmutableMethodReference bypassRef = new ImmutableMethodReference(
            "Lcom/android/server/am/FcmWakeFilter;", "shouldBypassAlertRateLimit",
            Collections.singletonList("Ljava/lang/String;"), "Z");
        Label stock = mut.newLabelForIndex(0);
        int cur = 0;
        mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, 0, recReg));
        mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, 0, stock));
        mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 1, 0, 0, 0, 0, 0, getSbnRef));
        mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, 0));
        mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, 0, stock));
        mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 1, 0, 0, 0, 0, 0, getPkgRef));
        mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, 0));
        mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, 0, 0, 0, 0, 0, bypassRef));
        mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, 0));
        mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, 0, stock));
        mut.addInstruction(cur++, new BuilderInstruction11n(Opcode.CONST_4, 0, 0));
        mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.RETURN, 0));
        return new ImmutableMethod(
            m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
            m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut);
    }

    /**
     * Resolves Alarm.sourcePackage (or Alarm.packageName fallback) from existing AlarmManagerServiceStubImpl reads
     * so V19 alarm hooks never emit a field reference absent on the target ROM.
     */
    private static FieldReference findAlarmPackageField(ClassDef cd) {
        FieldReference fallbackPkg = null;
        for (Method m : cd.getMethods()) {
            if (m.getImplementation() == null) continue;
            for (com.android.tools.smali.dexlib2.iface.instruction.Instruction ins : m.getImplementation().getInstructions()) {
                if (ins.getOpcode() != Opcode.IGET_OBJECT || !(ins instanceof ReferenceInstruction)) continue;
                Reference ref = ((ReferenceInstruction) ins).getReference();
                if (ref instanceof FieldReference) {
                    FieldReference fr = (FieldReference) ref;
                    if ("Lcom/android/server/alarm/Alarm;".equals(fr.getDefiningClass())
                            && "Ljava/lang/String;".equals(fr.getType())) {
                        if ("sourcePackage".equals(fr.getName())) {
                            return fr;
                        }
                        if ("packageName".equals(fr.getName()) && fallbackPkg == null) {
                            fallbackPkg = fr;
                        }
                    }
                }
            }
        }
        return fallbackPkg;
    }

    /**
     * Makes adjustAlarmLocked treat an exempt alarm exactly like "screen on and network available":
     *   if (!isScreenOn() || !mNetAvailable) elapsed = requested + 72 h;   // stock deferral
     *   return a.setPolicyElapsed(5, elapsed);                             // 0 = no deferral
     * The check goes right before isScreenOn() and jumps to setPolicyElapsed with the still-zero value, so an
     * alarm deferred at the previous screen-off is also released when the screen turns on inside the grace window.
     * Returns null (caller falls back to the entry hook) unless the method has exactly this shape.
     */
    private static Method hookAdjustAlarmDeferral(Method m, FieldReference alarmPkgField) {
        if (!"Z".equals(m.getReturnType()) || m.getImplementation() == null || alarmPkgField == null
                || AccessFlags.STATIC.isSet(m.getAccessFlags())
                || m.getParameterTypes().size() != 1
                || !"Lcom/android/server/alarm/Alarm;".equals(m.getParameterTypes().get(0).toString())) {
            return null;
        }
        MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
        List<BuilderInstruction> insns = mut.getInstructions();
        int alarmReg = DexUtils.paramRegister(m, mut.getRegisterCount(), 0);
        int screenIdx = -1;
        for (int i = 0; i < insns.size(); i++) {
            if (!(insns.get(i) instanceof ReferenceInstruction)) continue;
            Reference ref = ((ReferenceInstruction) insns.get(i)).getReference();
            if (ref instanceof MethodReference && "isScreenOn".equals(((MethodReference) ref).getName())
                    && "Z".equals(((MethodReference) ref).getReturnType())
                    && ((MethodReference) ref).getParameterTypes().isEmpty()) {
                if (screenIdx != -1) return null;
                screenIdx = i;
            }
        }
        // const-wide rT, 0 | invoke isScreenOn | move-result rX | if-eqz rX, :defer | iget-boolean rX, mNetAvailable | if-nez rX, :apply
        if (screenIdx < 1 || screenIdx + 4 >= insns.size() || alarmReg < 0 || alarmReg >= 16) return null;
        BuilderInstruction zero = insns.get(screenIdx - 1);
        BuilderInstruction result = insns.get(screenIdx + 1);
        BuilderInstruction netRead = insns.get(screenIdx + 3);
        BuilderInstruction netBranch = insns.get(screenIdx + 4);
        if (zero.getOpcode() != Opcode.CONST_WIDE_16 || ((WideLiteralInstruction) zero).getWideLiteral() != 0L
                || result.getOpcode() != Opcode.MOVE_RESULT
                || insns.get(screenIdx + 2).getOpcode() != Opcode.IF_EQZ
                || netRead.getOpcode() != Opcode.IGET_BOOLEAN
                || !"mNetAvailable".equals(((FieldReference) ((ReferenceInstruction) netRead).getReference()).getName())
                || netBranch.getOpcode() != Opcode.IF_NEZ
                || !insns.get(screenIdx).getLocation().getLabels().isEmpty()
                || DexUtils.isInsideTryBlock(mut, screenIdx)
                || !DexUtils.isRegisterUnmodifiedBefore(mut, alarmReg, screenIdx)) {
            return null;
        }
        int elapsedReg = ((OneRegisterInstruction) zero).getRegisterA();
        int scratch = ((OneRegisterInstruction) result).getRegisterA();
        Label apply = ((BuilderInstruction21t) netBranch).getTarget();
        int applyIdx = apply.getLocation().getIndex();
        if (scratch >= 16 || scratch == alarmReg || scratch == elapsedReg || scratch == elapsedReg + 1
                || applyIdx <= screenIdx + 4 || applyIdx + 1 >= insns.size()
                || !DexUtils.isRegisterDeadAt(mut, screenIdx, scratch)) {
            return null;
        }
        // :apply must be "const/4 rP, 5; invoke-virtual {alarm, rP, rT, rT+1}, Alarm.setPolicyElapsed(IJ)Z"
        BuilderInstruction setPolicy = insns.get(applyIdx + 1);
        if (insns.get(applyIdx).getOpcode() != Opcode.CONST_4 || setPolicy.getOpcode() != Opcode.INVOKE_VIRTUAL) return null;
        MethodReference policyRef = (MethodReference) ((ReferenceInstruction) setPolicy).getReference();
        FiveRegisterInstruction policyArgs = (FiveRegisterInstruction) setPolicy;
        if (!"setPolicyElapsed".equals(policyRef.getName()) || policyArgs.getRegisterCount() != 4
                || policyArgs.getRegisterC() != alarmReg || policyArgs.getRegisterE() != elapsedReg) {
            return null;
        }
        int cur = screenIdx;
        mut.addInstruction(cur++, new BuilderInstruction22c(Opcode.IGET_OBJECT, scratch, alarmReg, alarmPkgField));
        mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, scratch, 0, 0, 0, 0, new ImmutableMethodReference(
            "Lcom/android/server/am/FcmWakeFilter;", "shouldExemptAlarm", Collections.singletonList("Ljava/lang/String;"), "Z")));
        mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, scratch));
        mut.addInstruction(cur, new BuilderInstruction21t(Opcode.IF_NEZ, scratch, apply));
        return new ImmutableMethod(
            m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
            m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut);
    }

    /**
     * Prepends a GMS/wake-grace exemption to AlarmManagerServiceStubImpl methods:
     *   if (alarm != null && FcmWakeFilter.shouldExemptAlarm(alarm.sourcePackage)) return returnValOnExempt;
     */
    private static Method hookAlarmExempt(Method m, FieldReference alarmPkgField, boolean returnValOnExempt) {
        if (!"Z".equals(m.getReturnType()) || m.getImplementation() == null || alarmPkgField == null) return null;
        int alarmIdx = -1;
        List<? extends CharSequence> params = m.getParameterTypes();
        for (int i = 0; i < params.size(); i++) {
            if ("Lcom/android/server/alarm/Alarm;".equals(params.get(i).toString())) {
                alarmIdx = i;
                break;
            }
        }
        if (alarmIdx < 0) return null;
        MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
        int totalRegs = mut.getRegisterCount();
        int locals = totalRegs - DexUtils.paramRegCount(m);
        int alarmReg = DexUtils.paramRegister(m, totalRegs, alarmIdx);
        // addInstruction(0, ...) prepends a new MethodLocation before original index 0, shifting any
        // try block starting at index 0 forward; therefore the preamble never enters that try block.
        if (locals < 1 || alarmReg < 0) {
            System.err.println("    -> [SKIP] AlarmManagerServiceStubImpl." + m.getName()
                + " has an unexpected frame (locals=" + locals + ", alarmReg=v" + alarmReg + ")");
            return null;
        }
        ImmutableMethodReference exemptRef = new ImmutableMethodReference(
            "Lcom/android/server/am/FcmWakeFilter;", "shouldExemptAlarm",
            Collections.singletonList("Ljava/lang/String;"), "Z");
        Label stock = mut.newLabelForIndex(0);
        int cur = 0;
        mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, 0, alarmReg));
        mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, 0, stock));
        mut.addInstruction(cur++, new BuilderInstruction22c(Opcode.IGET_OBJECT, 0, 0, alarmPkgField));
        mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, 0, 0, 0, 0, 0, exemptRef));
        mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, 0));
        mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, 0, stock));
        mut.addInstruction(cur++, new BuilderInstruction11n(Opcode.CONST_4, 0, returnValOnExempt ? 1 : 0));
        mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.RETURN, 0));
        return new ImmutableMethod(
            m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
            m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut);
    }

    /**
     * Prepends a zero-overhead frozen-first screen-off GMS / wake-grace thaw path to
     * GreezeManagerService.isRestrictBackgroundAction:
     *   if (!isUidFrozen(calleeUid)) return true; // 99.9% active-process fast path
     *   if (FcmWakeFilter.shouldThawBackgroundAction(callerPkgName, calleePkgName)) {
     *       thawUidAsync(calleeUid, 1000, localhost);
     *       return true;
     *   }
     * Checking isUidFrozen() FIRST avoids calling shouldThawBackgroundAction on non-frozen
     * processes (no hot-path overhead, no false counter increments, no wake_grace pollution).
     */
    private static Method hookIsRestrictBackgroundAction(Method m) {
        if (!"Z".equals(m.getReturnType()) || AccessFlags.STATIC.isSet(m.getAccessFlags())
                || m.getImplementation() == null) {
            return null;
        }
        List<? extends CharSequence> params = m.getParameterTypes();
        if (params.size() != 5
                || !"Ljava/lang/String;".equals(params.get(0).toString())
                || !"I".equals(params.get(1).toString())
                || !"Ljava/lang/String;".equals(params.get(2).toString())
                || !"I".equals(params.get(3).toString())
                || !"Ljava/lang/String;".equals(params.get(4).toString())) {
            return null;
        }
        MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
        int totalRegs = mut.getRegisterCount();
        int locals = totalRegs - DexUtils.paramRegCount(m);
        int thisReg = locals;
        int localhostReg = DexUtils.paramRegister(m, totalRegs, 0);
        int callerPkgReg = DexUtils.paramRegister(m, totalRegs, 2);
        int calleeUidReg = DexUtils.paramRegister(m, totalRegs, 3);
        int calleePkgReg = DexUtils.paramRegister(m, totalRegs, 4);
        if (locals < 4 || localhostReg < 0 || callerPkgReg < 0 || calleeUidReg < 0 || calleePkgReg < 0
                || DexUtils.isInsideTryBlock(mut, 0)) {
            return null;
        }

        MethodReference isFrozenRef = null;
        MethodReference thawAsyncRef = null;
        for (BuilderInstruction ins : mut.getInstructions()) {
            if (!(ins instanceof ReferenceInstruction)) continue;
            Reference ref = ((ReferenceInstruction) ins).getReference();
            if (!(ref instanceof MethodReference)) continue;
            MethodReference mr = (MethodReference) ref;
            if (!"Lcom/miui/server/greeze/GreezeManagerService;".equals(mr.getDefiningClass())) continue;
            if (isFrozenRef == null && "isUidFrozen".equals(mr.getName())
                    && "Z".equals(mr.getReturnType()) && mr.getParameterTypes().size() == 1
                    && "I".equals(mr.getParameterTypes().get(0).toString())) {
                isFrozenRef = mr;
            } else if (thawAsyncRef == null && "thawUidAsync".equals(mr.getName())
                    && "V".equals(mr.getReturnType()) && mr.getParameterTypes().size() == 3
                    && "I".equals(mr.getParameterTypes().get(0).toString())
                    && "I".equals(mr.getParameterTypes().get(1).toString())
                    && "Ljava/lang/String;".equals(mr.getParameterTypes().get(2).toString())) {
                thawAsyncRef = mr;
            }
        }
        if (isFrozenRef == null || thawAsyncRef == null) {
            return null;
        }

        ImmutableMethodReference thawBgRef = new ImmutableMethodReference(
            "Lcom/android/server/am/FcmWakeFilter;", "shouldThawBackgroundAction",
            Arrays.asList("Ljava/lang/String;", "Ljava/lang/String;"), "Z");

        Label stock = mut.newLabelForIndex(0);
        int cur = 0;
        // 1. Check isUidFrozen(calleeUid) FIRST before invoking FcmWakeFilter
        mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, 0, thisReg));
        mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_FROM16, 1, calleeUidReg));
        mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 0, 1, 0, 0, 0, isFrozenRef));
        mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, 2));

        // 2. Frozen-only slow path
        int frozenIdx = cur;
        mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, 0, callerPkgReg));
        mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, 1, calleePkgReg));
        mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 2, 0, 1, 0, 0, 0, thawBgRef));
        mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, 0));
        mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, 0, stock));
        mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, 0, thisReg));
        mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_FROM16, 1, calleeUidReg));
        mut.addInstruction(cur++, new BuilderInstruction21s(Opcode.CONST_16, 2, 1000));
        mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, 3, localhostReg));
        mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 4, 0, 1, 2, 3, 0, thawAsyncRef));
        mut.addInstruction(cur++, new BuilderInstruction11n(Opcode.CONST_4, 0, 1));
        mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.RETURN, 0));

        // 3. Insert active-process early return before frozenIdx so frozenLabel stays attached to step 2
        Label frozenLabel = mut.newLabelForIndex(frozenIdx);
        int fastCur = frozenIdx;
        mut.addInstruction(fastCur++, new BuilderInstruction21t(Opcode.IF_NEZ, 2, frozenLabel));
        mut.addInstruction(fastCur++, new BuilderInstruction11n(Opcode.CONST_4, 0, 1));
        mut.addInstruction(fastCur++, new BuilderInstruction11x(Opcode.RETURN, 0));

        return new ImmutableMethod(
            m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
            m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut);
    }

    /**
     * Prepends a GMS / 15s wake-grace shield to GreezeManagerService.freezeProcess(RunningProcess, long, int, String)Z
     * so direct PID freeze callers (freezePids / ActionExecute.freezeNonKeyProcesses) cannot bypass V9.
     * Checks both RunningProcess.processName (incl. dotted "com.google.android.gms.persistent")
     * and RunningProcess.pkgList when available.
     */
    private static Method hookFreezeProcess(Method m, boolean hasPkgListField) {
        if (!"Z".equals(m.getReturnType()) || AccessFlags.STATIC.isSet(m.getAccessFlags())
                || m.getImplementation() == null) {
            return null;
        }
        List<? extends CharSequence> params = m.getParameterTypes();
        if (params.isEmpty() || !"Lcom/miui/server/greeze/RunningProcess;".equals(params.get(0).toString())) {
            return null;
        }
        MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
        int totalRegs = mut.getRegisterCount();
        int locals = totalRegs - DexUtils.paramRegCount(m);
        int rpReg = DexUtils.paramRegister(m, totalRegs, 0);
        if (locals < 1 || rpReg < 0 || DexUtils.isInsideTryBlock(mut, 0)) {
            return null;
        }
        ImmutableFieldReference procNameField = new ImmutableFieldReference(
            "Lcom/miui/server/greeze/RunningProcess;", "processName", "Ljava/lang/String;");
        Label stock = mut.newLabelForIndex(0);
        int cur = 0;
        mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, 0, rpReg));
        mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, 0, stock));
        if (hasPkgListField && locals >= 2) {
            ImmutableFieldReference pkgListField = new ImmutableFieldReference(
                "Lcom/miui/server/greeze/RunningProcess;", "pkgList", "[Ljava/lang/String;");
            ImmutableMethodReference shieldProcRef = new ImmutableMethodReference(
                "Lcom/android/server/am/FcmWakeFilter;", "shouldShieldProcessFromFreeze",
                Arrays.asList("Ljava/lang/String;", "[Ljava/lang/String;"), "Z");
            mut.addInstruction(cur++, new BuilderInstruction22c(Opcode.IGET_OBJECT, 1, 0, pkgListField));
            mut.addInstruction(cur++, new BuilderInstruction22c(Opcode.IGET_OBJECT, 0, 0, procNameField));
            mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 2, 0, 1, 0, 0, 0, shieldProcRef));
        } else {
            ImmutableMethodReference shieldRef = new ImmutableMethodReference(
                "Lcom/android/server/am/FcmWakeFilter;", "shouldShieldFromFreeze",
                Collections.singletonList("Ljava/lang/String;"), "Z");
            mut.addInstruction(cur++, new BuilderInstruction22c(Opcode.IGET_OBJECT, 0, 0, procNameField));
            mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, 0, 0, 0, 0, 0, shieldRef));
        }
        mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, 0));
        mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, 0, stock));
        mut.addInstruction(cur++, new BuilderInstruction11n(Opcode.CONST_4, 0, 0));
        mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.RETURN, 0));
        return new ImmutableMethod(
            m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
            m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut);
    }

    /**
     * Prepends a GMS / wake-grace guard to GreezeManagerService.isAllowByGoogleFreeze(int uid, String pkgName)Z
     * so isRestrictReceiver always reaches our V2 isAllowBroadcast hook even if powmillet/CTS mode is enabled.
     */
    private static Method hookIsAllowByGoogleFreeze(Method m, MethodReference getPkgFromUidRef) {
        if (!"Z".equals(m.getReturnType()) || AccessFlags.STATIC.isSet(m.getAccessFlags())
                || m.getImplementation() == null) {
            return null;
        }
        List<? extends CharSequence> params = m.getParameterTypes();
        if (params.size() != 2
                || !"I".equals(params.get(0).toString())
                || !"Ljava/lang/String;".equals(params.get(1).toString())) {
            return null;
        }
        MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
        int totalRegs = mut.getRegisterCount();
        int locals = totalRegs - DexUtils.paramRegCount(m);
        int thisReg = locals;
        int uidReg = DexUtils.paramRegister(m, totalRegs, 0);
        int pkgReg = DexUtils.paramRegister(m, totalRegs, 1);
        if (locals < 1 || uidReg < 0 || pkgReg < 0 || DexUtils.isInsideTryBlock(mut, 0)) {
            return null;
        }
        ImmutableMethodReference shieldRef = new ImmutableMethodReference(
            "Lcom/android/server/am/FcmWakeFilter;", "shouldShieldFromFreeze",
            Collections.singletonList("Ljava/lang/String;"), "Z");
        Label stock = mut.newLabelForIndex(0);
        int cur = 0;
        mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, 0, pkgReg));
        if (locals >= 2 && getPkgFromUidRef != null) {
            int havePkgIdx = cur;
            mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, 0, 0, 0, 0, 0, shieldRef));
            mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, 0));
            mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, 0, stock));
            mut.addInstruction(cur++, new BuilderInstruction11n(Opcode.CONST_4, 0, 0));
            mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.RETURN, 0));

            Label havePkgLabel = mut.newLabelForIndex(havePkgIdx);
            int fb = havePkgIdx;
            mut.addInstruction(fb++, new BuilderInstruction21t(Opcode.IF_NEZ, 0, havePkgLabel));
            mut.addInstruction(fb++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, 0, thisReg));
            mut.addInstruction(fb++, new BuilderInstruction22x(Opcode.MOVE_FROM16, 1, uidReg));
            mut.addInstruction(fb++, new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 0, 1, 0, 0, 0, getPkgFromUidRef));
            mut.addInstruction(fb++, new BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, 0));
        } else {
            mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, 0, 0, 0, 0, 0, shieldRef));
            mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, 0));
            mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, 0, stock));
            mut.addInstruction(cur++, new BuilderInstruction11n(Opcode.CONST_4, 0, 0));
            mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.RETURN, 0));
        }
        return new ImmutableMethod(
            m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
            m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut);
    }

    /**
     * Patches the notifyExcuteServices Runnable inner class (e.g. GreezeManagerService$21.run) so that
     * when !mScreenOn && !isSystemOrMiuiImportantApp(uid), apps inside their 15s post-C2DM wake grace
     * window (or GMS/GSF) still jump to thawUid(...) instead of updateScreenOffLimitUid(...).
     */
    private static Method hookNotifyExcuteServicesRunnable(Method m, MethodReference getPkgFromUidRef) {
        if (m.getImplementation() == null || getPkgFromUidRef == null || AccessFlags.STATIC.isSet(m.getAccessFlags())) {
            return null;
        }
        MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
        List<BuilderInstruction> insns = mut.getInstructions();
        int totalRegs = mut.getRegisterCount();
        int locals = totalRegs - DexUtils.paramRegCount(m);
        int thisReg = locals;
        if (locals < 2 || thisReg < 0 || thisReg >= 16) {
            return null;
        }

        int importantCallIdx = -1;
        boolean hasLimitCall = false;
        boolean hasThawCall = false;
        FieldReference this0Field = null;
        FieldReference uidField = null;

        for (int i = 0; i < insns.size(); i++) {
            BuilderInstruction ins = insns.get(i);
            if (!(ins instanceof ReferenceInstruction)) continue;
            Reference ref = ((ReferenceInstruction) ins).getReference();
            if (ref instanceof MethodReference) {
                MethodReference mr = (MethodReference) ref;
                if (importantCallIdx == -1
                        && "Lcom/miui/server/greeze/AurogonImmobulusMode;".equals(mr.getDefiningClass())
                        && "isSystemOrMiuiImportantApp".equals(mr.getName())
                        && "Z".equals(mr.getReturnType())
                        && mr.getParameterTypes().size() == 1
                        && "I".equals(mr.getParameterTypes().get(0).toString())) {
                    importantCallIdx = i;
                } else if ("updateScreenOffLimitUid".equals(mr.getName())) {
                    hasLimitCall = true;
                } else if ("thawUid".equals(mr.getName())
                        && "Lcom/miui/server/greeze/GreezeManagerService;".equals(mr.getDefiningClass())) {
                    hasThawCall = true;
                }
            } else if (ref instanceof FieldReference) {
                FieldReference fr = (FieldReference) ref;
                if (m.getDefiningClass().equals(fr.getDefiningClass())) {
                    if (this0Field == null && ins.getOpcode() == Opcode.IGET_OBJECT
                            && "Lcom/miui/server/greeze/GreezeManagerService;".equals(fr.getType())) {
                        this0Field = fr;
                    } else if (uidField == null && ins.getOpcode() == Opcode.IGET
                            && "I".equals(fr.getType())) {
                        uidField = fr;
                    }
                }
            }
        }

        if (importantCallIdx < 0 || !hasLimitCall || !hasThawCall
                || this0Field == null || uidField == null
                || importantCallIdx + 3 >= insns.size()) {
            return null;
        }

        BuilderInstruction mrIns = insns.get(importantCallIdx + 1);
        BuilderInstruction brIns = insns.get(importantCallIdx + 2);
        if (mrIns.getOpcode() != Opcode.MOVE_RESULT
                || !(brIns instanceof BuilderInstruction21t)
                || brIns.getOpcode() != Opcode.IF_NEZ) {
            return null;
        }
        int resReg = ((OneRegisterInstruction) mrIns).getRegisterA();
        BuilderInstruction21t branch = (BuilderInstruction21t) brIns;
        if (branch.getRegisterA() != resReg) {
            return null;
        }
        Label thawLabel = branch.getTarget();
        int fallIdx = importantCallIdx + 3;
        int thawIdx = thawLabel.getLocation().getIndex();
        if (thawIdx <= fallIdx || thawIdx >= insns.size()
                || !insns.get(fallIdx).getLocation().getLabels().isEmpty()
                || DexUtils.isInsideTryBlock(mut, fallIdx)
                || !DexUtils.isRegisterUnmodifiedBefore(mut, thisReg, fallIdx)) {
            return null;
        }

        // Find two distinct provably-dead local registers (<16) at BOTH fallIdx and thawIdx.
        int rObj = -1;
        int rUid = -1;
        int limit = Math.min(16, locals);
        for (int r = 0; r < limit; r++) {
            if (r == thisReg) continue;
            if (DexUtils.isRegisterDeadAt(mut, fallIdx, r) && DexUtils.isRegisterDeadAt(mut, thawIdx, r)) {
                if (rObj == -1) {
                    rObj = r;
                } else {
                    rUid = r;
                    break;
                }
            }
        }
        if (rObj < 0 || rUid < 0) {
            return null;
        }

        ImmutableMethodReference shieldRef = new ImmutableMethodReference(
            "Lcom/android/server/am/FcmWakeFilter;", "shouldShieldFromFreeze",
            Collections.singletonList("Ljava/lang/String;"), "Z");

        int cur = fallIdx;
        mut.addInstruction(cur++, new BuilderInstruction22c(Opcode.IGET_OBJECT, rObj, thisReg, this0Field));
        mut.addInstruction(cur++, new BuilderInstruction22c(Opcode.IGET, rUid, thisReg, uidField));
        mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_VIRTUAL, 2, rObj, rUid, 0, 0, 0, getPkgFromUidRef));
        mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT_OBJECT, rObj));
        mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, rObj, 0, 0, 0, 0, shieldRef));
        mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, rObj));
        mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_NEZ, rObj, thawLabel));

        return new ImmutableMethod(
            m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
            m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut);
    }
}
