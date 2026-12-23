package com.hyperos.fcm.patcher.hyperos.os3.android16.cn;

import com.android.tools.smali.dexlib2.AccessFlags;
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
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21s;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21t;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction22x;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction35c;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction3rc;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderSwitchElement;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MultiDexContainer;
import com.android.tools.smali.dexlib2.iface.instruction.Instruction;
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.reference.FieldReference;
import com.android.tools.smali.dexlib2.iface.reference.MethodReference;
import com.android.tools.smali.dexlib2.iface.reference.Reference;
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
 * Dedicated services.jar Patcher for Xiaomi HyperOS 3.0 (Android 16 / SDK 36) China.
 * Preserves the exact, verified BroadcastController bytecode modification.
 */
public class Hyperos3A16CnServicesPatcher {

    public static PatchResult patchServicesJar(File sourceJar, File destJar, File workDir, File patcherJar) {
        PatchResult result = new PatchResult();

        try {
            MultiDexContainer<? extends DexBackedDexFile> container =
                DexFileFactory.loadDexContainer(sourceJar, null);

            List<String> entryNames = container.getDexEntryNames();
            System.out.println("[HyperOS 3.0 / A16 CN services.jar] Scanning Multi-DEX container (" + entryNames.size() + " DEX entries)...");

            for (String en : entryNames) {
                if (en != null && en.contains("/")) {
                    result.success = false;
                    result.details = "Unsupported DEX v041 multi-DEX container entry '" + en
                        + "' in services.jar (fail-closed to prevent sub-DEX loss)";
                    System.err.println("  -> [FAIL] " + result.details);
                    return result;
                }
            }

            List<ClassDef> fcmFilterClassDefs = DexUtils.findClassesByPrefix(patcherJar, "Lcom/android/server/am/FcmWakeFilter;");
            if (!fcmFilterClassDefs.isEmpty()) {
                System.out.println("  -> [FOUND] Located " + fcmFilterClassDefs.size() + " FcmWakeFilter ClassDef(s) in patcher engine");
            } else {
                result.success = false;
                result.details = "FcmWakeFilter ClassDef not found in patcher engine; aborting to prevent unlinked bytecode";
                System.err.println("  -> [FAIL] " + result.details);
                return result;
            }

            String carrierEntryName = DexUtils.selectCarrierDexEntry(container);
            System.out.println("  -> [DEX-GUARD] Designated carrier entry for FcmWakeFilter: " + carrierEntryName);

            // Pre-scan max safe DEX API, duplicate class types (ported ROM spill protection),
            // and whether BroadcastController exists (fall back to ActivityManagerService on early A13/A14 HyperOS 1.0).
            int maxEntryApi = 0;
            boolean hasBroadcastController = false;
            Set<String> preSeenTypes = new HashSet<>();
            Set<String> duplicateTypes = new HashSet<>();
            for (String en : entryNames) {
                MultiDexContainer.DexEntry<? extends DexBackedDexFile> preEntry = container.getEntry(en);
                if (preEntry == null) continue;
                DexBackedDexFile preDex = preEntry.getDexFile();
                if (preDex.getOpcodes() != null) {
                    maxEntryApi = Math.max(maxEntryApi, preDex.getOpcodes().api);
                }
                for (ClassDef cd : preDex.getClasses()) {
                    String t = cd.getType();
                    if ("Lcom/android/server/am/BroadcastController;".equals(t)) {
                        hasBroadcastController = true;
                    }
                    if (!DexUtils.isFcmWakeFilterType(t) && !preSeenTypes.add(t)) {
                        duplicateTypes.add(t);
                    }
                }
            }
            int safeDetectedApi = Math.min(34, Math.max(29, maxEntryApi));
            Opcodes detectedOpcodes = Opcodes.forApi(safeDetectedApi);
            String v1TargetClass = hasBroadcastController
                ? "Lcom/android/server/am/BroadcastController;"
                : "Lcom/android/server/am/ActivityManagerService;";
            String v1TargetSimple = hasBroadcastController ? "BroadcastController" : "ActivityManagerService";

            Map<String, byte[]> replacementDexMap = new HashMap<>();
            List<ClassDef> spilledClasses = new ArrayList<>();
            Map<String, Integer> spilledOriginDexIdx = new HashMap<>();
            boolean targetFound = false;
            boolean wakeHookInjected = false;
            String v1HookedMethodName = v1TargetSimple + ".broadcastIntentLockedTraced";
            int firstBcDexIdx = Integer.MAX_VALUE;
            boolean firstBcHooked = false;
            String firstBcMethodName = v1HookedMethodName;
            int bcOccurrences = 0;

            // Process entries in ascending DEX index order, with carrier entry last so spilled classes land cleanly in it.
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

                    if (type.equals(v1TargetClass)) {
                        targetFound = true;
                        bcOccurrences++;
                        int curDexIdx = curEntryDexIdx;
                        if (bcOccurrences > 1) {
                            System.out.println("  -> [WARNING] Duplicate " + v1TargetSimple + " found in " + entryName
                                + " (ported ROM shadowing risk; ART loads lowest-index DEX first)");
                        } else {
                            System.out.println("  -> Located " + v1TargetSimple + " in " + entryName);
                        }

                        List<Method> classMethods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            classMethods.add(m);
                        }

                        // Prefer an eligible broadcastIntentLockedTraced overload; fall back to broadcastIntentLocked
                        // whenever broadcastIntentLockedTraced is absent or ineligible (e.g. ownLocals==0 / missing Intent).
                        String targetMethodName = "broadcastIntentLockedTraced";
                        int primaryIdx = findPrimaryBroadcastMethodIndex(classMethods, "broadcastIntentLockedTraced");
                        if (primaryIdx < 0) {
                            targetMethodName = "broadcastIntentLocked";
                            primaryIdx = findPrimaryBroadcastMethodIndex(classMethods, "broadcastIntentLocked");
                        }
                        boolean hookedInThisClass = false;
                        String hookedMethodInClass = v1TargetSimple + "." + targetMethodName;

                        List<Method> methods = new ArrayList<>(classMethods.size());
                        for (int i = 0; i < classMethods.size(); i++) {
                            Method m = classMethods.get(i);
                            if (i == primaryIdx) {
                                if (methodCallsFcmWakeFilter(m, "applyFlags")) {
                                    System.out.println("  -> [PASS] " + v1TargetSimple + "." + m.getName()
                                        + " already invokes FcmWakeFilter.applyFlags (idempotent skip)");
                                    methods.add(m);
                                    wakeHookInjected = true;
                                    hookedInThisClass = true;
                                    hookedMethodInClass = v1TargetSimple + "." + targetMethodName;
                                    v1HookedMethodName = hookedMethodInClass;
                                    continue;
                                }
                                int intentParamIdx = findIntentParamIndex(m);
                                MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
                                int totalRegs = mut.getRegisterCount();
                                int ownLocals = totalRegs - DexUtils.paramRegCount(m);
                                int intentReg = DexUtils.paramRegister(m, totalRegs, intentParamIdx);

                                int callingUidParamIdx = DexUtils.findCallingUidParamIndex(m, intentParamIdx);
                                int callingUidReg = (callingUidParamIdx >= 0 && ownLocals >= 2)
                                    ? DexUtils.paramRegister(m, totalRegs, callingUidParamIdx)
                                    : -1;

                                Label endLabel = mut.newLabelForIndex(0);

                                int cur = 0;
                                // 1. move-object/from16 v0, intentReg
                                mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, 0, intentReg));
                                // 2. if-eqz v0, :endLabel
                                mut.addInstruction(cur++, new BuilderInstruction21t(Opcode.IF_EQZ, 0, endLabel));
                                if (callingUidReg >= 0) {
                                    System.out.println("  -> Injecting FcmWakeFilter hook into " + m.getName()
                                        + " (Intent reg: v" + intentReg + ", callingUid reg: v" + callingUidReg + ")");
                                    ImmutableMethodReference applyFlagsRef = new ImmutableMethodReference(
                                        "Lcom/android/server/am/FcmWakeFilter;", "applyFlags",
                                        Arrays.asList("Landroid/content/Intent;", "I"), "V");
                                    // 3. move/from16 v1, callingUidReg
                                    mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_FROM16, 1, callingUidReg));
                                    // 4. invoke-static {v0, v1}, FcmWakeFilter->applyFlags(Intent, int)V
                                    mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 2, 0, 1, 0, 0, 0, applyFlagsRef));
                                } else {
                                    System.out.println("  -> Injecting FcmWakeFilter hook into " + m.getName()
                                        + " (Intent reg: v" + intentReg + ", 1-arg fallback)");
                                    ImmutableMethodReference applyFlagsRef = new ImmutableMethodReference(
                                        "Lcom/android/server/am/FcmWakeFilter;", "applyFlags",
                                        Collections.singletonList("Landroid/content/Intent;"), "V");
                                    // 3. invoke-static {v0}, FcmWakeFilter->applyFlags(Intent)V
                                    mut.addInstruction(cur++, new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, 0, 0, 0, 0, 0, applyFlagsRef));
                                }

                                methods.add(new ImmutableMethod(
                                    m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                    m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
                                dexModified = true;
                                wakeHookInjected = true;
                                hookedInThisClass = true;
                                hookedMethodInClass = v1TargetSimple + "." + targetMethodName;
                                v1HookedMethodName = hookedMethodInClass;
                            } else {
                                methods.add(m);
                            }
                        }

                        if (curDexIdx < firstBcDexIdx) {
                            firstBcDexIdx = curDexIdx;
                            firstBcHooked = hookedInThisClass;
                            firstBcMethodName = hookedMethodInClass;
                        }

                        classesList.add(new ImmutableClassDef(
                            cd.getType(), cd.getAccessFlags(), cd.getSuperclass(), cd.getInterfaces(),
                            cd.getSourceFile(), cd.getAnnotations(), cd.getFields(), methods));
                    } else if (type.equals("Lcom/android/server/notification/NotificationAttentionHelper;")) {
                        System.out.println("  -> Located NotificationAttentionHelper in " + entryName);

                        List<Method> methods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            if (m.getName().equals("shouldMuteNotificationLocked") && m.getImplementation() != null) {
                                if (methodCallsFcmWakeFilter(m, "shouldSuppressGrouping", "filterAlertRateLimited")) {
                                    System.out.println("    -> [PASS] shouldMuteNotificationLocked already hooked with FcmWakeFilter (idempotent skip)");
                                    methods.add(m);
                                    result.v5_group_alert_fix = true;
                                    if (result.v5_note == null || result.v5_note.isEmpty()) {
                                        result.v5_note = "NotificationAttentionHelper.shouldMuteNotificationLocked (already hooked)";
                                    }
                                    continue;
                                }
                                // Wrap only the two mute reasons this module is meant to lift (group
                                // suppression, recently-noisy rate limit). Every other reason - Do Not
                                // Disturb, only-alert-once updates, silent posts, listener hints - stays stock.
                                String[] noteHolder = new String[1];
                                Method patched = wrapMuteReasons(m, noteHolder);
                                if (patched != null) {
                                    methods.add(patched);
                                    result.v5_group_alert_fix = true;
                                    result.v5_note = "NotificationAttentionHelper.shouldMuteNotificationLocked (" + noteHolder[0] + ")";
                                    dexModified = true;
                                } else {
                                    System.err.println("    -> [WARNING] group/rate-limit sites not found in shouldMuteNotificationLocked");
                                    methods.add(m);
                                }
                            } else if (m.getName().equals("buzzBeepBlinkLocked") && m.getImplementation() != null) {
                                if (methodCallsFcmWakeFilter(m, "shouldCancelEffectsOnUpdate", "shouldClearSoundOnUpdate")) {
                                    System.out.println("    -> [PASS] buzzBeepBlinkLocked already hooked with FcmWakeFilter (idempotent skip)");
                                    methods.add(m);
                                    result.v7_anti_mute_update = true;
                                    if (result.v7_note == null || result.v7_note.isEmpty()) {
                                        result.v7_note = "NotificationAttentionHelper.buzzBeepBlinkLocked (Anti-Mute On Update)";
                                    }
                                    continue;
                                }
                                MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
                                List<BuilderInstruction> insns = mut.getInstructions();

                                int soundKeyIdx = -1;
                                int vibKeyIdx = -1;
                                List<Integer> clearSoundCandidates = new ArrayList<>();
                                List<Integer> clearVibCandidates = new ArrayList<>();

                                for (int i = 0; i < insns.size(); i++) {
                                    BuilderInstruction ins = insns.get(i);
                                    if (!(ins instanceof ReferenceInstruction)) continue;
                                    Reference ref = ((ReferenceInstruction) ins).getReference();
                                    if (ref instanceof FieldReference) {
                                        FieldReference fr = (FieldReference) ref;
                                        if (soundKeyIdx == -1 && "mSoundNotificationKey".equals(fr.getName())) {
                                            soundKeyIdx = i;
                                        } else if (soundKeyIdx >= 0 && vibKeyIdx == -1 && "mVibrateNotificationKey".equals(fr.getName())) {
                                            vibKeyIdx = i;
                                        }
                                    } else if (ref instanceof MethodReference && isInvokeOpcode(ins.getOpcode())) {
                                        MethodReference mr = (MethodReference) ref;
                                        if ("V".equals(mr.getReturnType()) && mr.getParameterTypes().isEmpty()) {
                                            if (soundKeyIdx >= 0 && "clearSoundLocked".equals(mr.getName())) {
                                                clearSoundCandidates.add(i);
                                            } else if (vibKeyIdx >= 0 && "clearVibrateLocked".equals(mr.getName())) {
                                                clearVibCandidates.add(i);
                                            }
                                        }
                                    }
                                }

                                int clearSoundIdx = clearSoundCandidates.isEmpty()
                                    ? -1 : clearSoundCandidates.get(clearSoundCandidates.size() - 1);
                                int clearVibIdx = clearVibCandidates.isEmpty()
                                    ? -1 : clearVibCandidates.get(clearVibCandidates.size() - 1);

                                boolean hasClearSound = soundKeyIdx >= 0 && clearSoundIdx > soundKeyIdx;
                                boolean hasClearVib = vibKeyIdx > soundKeyIdx && clearVibIdx > vibKeyIdx;
                                int soundMoveIdx = -1;
                                int dstRegSound = -1;
                                int vibMoveIdx = -1;
                                int dstRegVib = -1;

                                if (hasClearSound && hasClearVib) {
                                    List<List<Integer>> preds = buildPredecessors(insns);
                                    BitSet catchHandlers = collectCatchHandlers(mut, insns.size());
                                    int totalRegsForTypes = mut.getRegisterCount();

                                    // Locate the move after mSoundNotificationKey (before mVibrateNotificationKey)
                                    // whose src register is provably Boolean (Z) and whose dst survives into a boolean branch.
                                    for (int i = soundKeyIdx + 1; i < vibKeyIdx; i++) {
                                        BuilderInstruction ins = insns.get(i);
                                        Opcode op = ins.getOpcode();
                                        if (ins instanceof TwoRegisterInstruction
                                                && (op == Opcode.MOVE_FROM16 || op == Opcode.MOVE || op == Opcode.MOVE_16)) {
                                            int dst = ((TwoRegisterInstruction) ins).getRegisterA();
                                            int src = ((TwoRegisterInstruction) ins).getRegisterB();
                                            if (dst >= 0 && dst < 256
                                                    && isProvenBooleanRegister(m, totalRegsForTypes, insns, preds, catchHandlers, i, src, 0)
                                                    && isUsedAsBooleanBranch(insns, i, dst, clearSoundIdx)) {
                                                soundMoveIdx = i;
                                                dstRegSound = dst;
                                                break;
                                            }
                                        }
                                    }

                                    int vibSearchEnd = Math.min(clearVibIdx, vibKeyIdx + 24);
                                    for (int i = vibKeyIdx + 1; i < vibSearchEnd; i++) {
                                        BuilderInstruction ins = insns.get(i);
                                        Opcode op = ins.getOpcode();
                                        if (ins instanceof TwoRegisterInstruction
                                                && (op == Opcode.MOVE_FROM16 || op == Opcode.MOVE || op == Opcode.MOVE_16)) {
                                            int dst = ((TwoRegisterInstruction) ins).getRegisterA();
                                            int src = ((TwoRegisterInstruction) ins).getRegisterB();
                                            if (dst >= 0 && dst < 256 && dst != dstRegSound
                                                    && isProvenBooleanRegister(m, totalRegsForTypes, insns, preds, catchHandlers, i, src, 0)
                                                    && isUsedAsBooleanBranch(insns, i, dst, clearVibIdx)) {
                                                vibMoveIdx = i;
                                                dstRegVib = dst;
                                                break;
                                            }
                                        }
                                    }
                                }

                                if (hasClearSound && hasClearVib && soundMoveIdx != -1 && vibMoveIdx != -1 && soundMoveIdx != vibMoveIdx) {
                                    // Prefer candidates that satisfy canHookClearGate.
                                    int gateSoundIdx = -1;
                                    for (int cand : clearSoundCandidates) {
                                        if (cand > soundMoveIdx && canHookClearGate(mut, insns, cand, dstRegSound)) {
                                            gateSoundIdx = cand;
                                        }
                                    }
                                    int gateVibIdx = -1;
                                    for (int cand : clearVibCandidates) {
                                        if (cand > vibMoveIdx && canHookClearGate(mut, insns, cand, dstRegVib)) {
                                            gateVibIdx = cand;
                                        }
                                    }

                                    ImmutableMethodReference wrapBoolRef = new ImmutableMethodReference(
                                        "Lcom/android/server/am/FcmWakeFilter;", "shouldCancelEffectsOnUpdate",
                                        Collections.singletonList("Z"), "Z");
                                    ImmutableMethodReference wrapFlagsRef = new ImmutableMethodReference(
                                        "Lcom/android/server/am/FcmWakeFilter;", "shouldCancelEffectsOnUpdate",
                                        Collections.singletonList("I"), "Z");

                                    int totalRegs = mut.getRegisterCount();
                                    int recordReg = DexUtils.paramTypeIs(m, 0, "Lcom/android/server/notification/NotificationRecord;")
                                        ? DexUtils.paramRegister(m, totalRegs, 0) : -1;
                                    MethodReference getFlagsRef = findRecordGetFlagsRef(insns);
                                    // Prove via backward CFG reachability that recordReg is never overwritten on any
                                    // path reaching either gate site (handles back-edges while allowing post-gate reuse).
                                    boolean canCheckInsistent = recordReg >= 0 && recordReg < 256
                                        && getFlagsRef != null
                                        && gateSoundIdx >= 0 && gateVibIdx >= 0
                                        && DexUtils.isRegisterUnmodifiedBefore(mut, recordReg, gateSoundIdx)
                                        && DexUtils.isRegisterUnmodifiedBefore(mut, recordReg, gateVibIdx);

                                    // The gates see only the updated record; remember at the "this.m*NotificationKey = key"
                                    // sites whether the alert that is actually playing loops.
                                    boolean trackOwner = canCheckInsistent
                                        && findAlertOwnerSite(m, mut, "mSoundNotificationKey", recordReg) >= 0
                                        && findAlertOwnerSite(m, mut, "mVibrateNotificationKey", recordReg) >= 0;
                                    ImmutableMethodReference soundGateRef = trackOwner ? new ImmutableMethodReference(
                                        "Lcom/android/server/am/FcmWakeFilter;", "shouldClearSoundOnUpdate",
                                        Collections.singletonList("I"), "Z") : wrapFlagsRef;
                                    ImmutableMethodReference vibGateRef = trackOwner ? new ImmutableMethodReference(
                                        "Lcom/android/server/am/FcmWakeFilter;", "shouldClearVibrationOnUpdate",
                                        Collections.singletonList("I"), "Z") : wrapFlagsRef;

                                    boolean hookedV7 = false;
                                    boolean usedInsistentSafeGate = false;

                                    if (gateSoundIdx >= 0 && gateVibIdx >= 0 && Math.abs(gateSoundIdx - gateVibIdx) >= 3) {
                                        // Preferred exact gate hook: runs ONLY when wasSound && !hasValidSound
                                        // (just before clearSoundLocked / clearVibrateLocked), preserving FLAG_INSISTENT (4)
                                        // so looping alarms/calls can still be stopped by silent updates.
                                        Label skipSoundLabel = mut.newLabelForIndex(gateSoundIdx + 1);
                                        Label skipVibLabel = mut.newLabelForIndex(gateVibIdx + 1);

                                        // Insert higher index first so the lower index remains valid regardless of D8 block ordering.
                                        boolean vibFirst = gateVibIdx > gateSoundIdx;
                                        int[] gateIndices = vibFirst
                                            ? new int[] { gateVibIdx, gateSoundIdx }
                                            : new int[] { gateSoundIdx, gateVibIdx };
                                        int[] gateRegs = vibFirst
                                            ? new int[] { dstRegVib, dstRegSound }
                                            : new int[] { dstRegSound, dstRegVib };
                                        Label[] gateLabels = vibFirst
                                            ? new Label[] { skipVibLabel, skipSoundLabel }
                                            : new Label[] { skipSoundLabel, skipVibLabel };

                                        if (canCheckInsistent) {
                                            System.out.println("    -> Injecting FLAG_INSISTENT-aware FcmWakeFilter.shouldCancelEffectsOnUpdate at clearSound/clearVibrate gates (clearSoundIdx="
                                                + gateSoundIdx + " cond=v" + dstRegSound + ", clearVibIdx=" + gateVibIdx + " cond=v" + dstRegVib + ", rec=v" + recordReg + ")");
                                            for (int gi = 0; gi < 2; gi++) {
                                                int gCur = gateIndices[gi];
                                                int gReg = gateRegs[gi];
                                                ImmutableMethodReference gRef = gateIndices[gi] == gateSoundIdx ? soundGateRef : vibGateRef;
                                                mut.addInstruction(gCur++, new BuilderInstruction3rc(Opcode.INVOKE_VIRTUAL_RANGE, recordReg, 1, getFlagsRef));
                                                mut.addInstruction(gCur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, gReg));
                                                mut.addInstruction(gCur++, new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, gReg, 1, gRef));
                                                mut.addInstruction(gCur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, gReg));
                                                mut.addInstruction(gCur++, new BuilderInstruction21t(Opcode.IF_EQZ, gReg, gateLabels[gi]));
                                            }
                                            if (trackOwner) {
                                                injectAlertOwnerNote(m, mut, "mSoundNotificationKey", "noteSoundOwner", recordReg, getFlagsRef);
                                                injectAlertOwnerNote(m, mut, "mVibrateNotificationKey", "noteVibrationOwner", recordReg, getFlagsRef);
                                                System.out.println("    -> Injecting looping-alert owner notes at mSoundNotificationKey/mVibrateNotificationKey");
                                            }
                                            usedInsistentSafeGate = true;
                                        } else {
                                            System.out.println("    -> Injecting FcmWakeFilter.shouldCancelEffectsOnUpdate at clearSound/clearVibrate gates (clearSoundIdx="
                                                + gateSoundIdx + " cond=v" + dstRegSound + ", clearVibIdx=" + gateVibIdx + " cond=v" + dstRegVib + ")");
                                            for (int gi = 0; gi < 2; gi++) {
                                                int gCur = gateIndices[gi];
                                                int gReg = gateRegs[gi];
                                                // Explicitly load boolean literal 1 into provably-dead gReg before invoking (Z)Z
                                                // so ART verifier sees an exact Boolean type regardless of upstream merges.
                                                mut.addInstruction(gCur++, gReg < 16
                                                    ? new BuilderInstruction11n(Opcode.CONST_4, gReg, 1)
                                                    : new BuilderInstruction21s(Opcode.CONST_16, gReg, 1));
                                                mut.addInstruction(gCur++, new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, gReg, 1, wrapBoolRef));
                                                mut.addInstruction(gCur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, gReg));
                                                mut.addInstruction(gCur++, new BuilderInstruction21t(Opcode.IF_EQZ, gReg, gateLabels[gi]));
                                            }
                                        }
                                        hookedV7 = true;
                                    } else if (!DexUtils.isInsideTryBlock(mut, soundMoveIdx + 1)
                                            && !DexUtils.isInsideTryBlock(mut, vibMoveIdx + 1)) {
                                        System.out.println("    -> Injecting FcmWakeFilter.shouldCancelEffectsOnUpdate into buzzBeepBlinkLocked (soundIdx="
                                            + soundMoveIdx + " dst=v" + dstRegSound + ", vibIdx=" + vibMoveIdx + " dst=v" + dstRegVib + ")");

                                        // Fallback: hook AFTER each proven-boolean move on dstReg using INVOKE_STATIC_RANGE (3rc).
                                        // Insert higher index first so the lower index stays valid.
                                        boolean vibFirst = vibMoveIdx > soundMoveIdx;
                                        int firstIdx = vibFirst ? vibMoveIdx : soundMoveIdx;
                                        int firstReg = vibFirst ? dstRegVib : dstRegSound;
                                        int secondIdx = vibFirst ? soundMoveIdx : vibMoveIdx;
                                        int secondReg = vibFirst ? dstRegSound : dstRegVib;

                                        mut.addInstruction(firstIdx + 1, new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, firstReg, 1, wrapBoolRef));
                                        mut.addInstruction(firstIdx + 2, new BuilderInstruction11x(Opcode.MOVE_RESULT, firstReg));

                                        mut.addInstruction(secondIdx + 1, new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, secondReg, 1, wrapBoolRef));
                                        mut.addInstruction(secondIdx + 2, new BuilderInstruction11x(Opcode.MOVE_RESULT, secondReg));
                                        hookedV7 = true;
                                    } else {
                                        System.err.println("    -> [WARNING] buzzBeepBlinkLocked gate unavailable and fallback move sites are inside try blocks; skipping V7 safely");
                                    }

                                    if (hookedV7) {
                                        methods.add(new ImmutableMethod(
                                            m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                            m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
                                        result.v7_anti_mute_update = true;
                                        result.v7_note = usedInsistentSafeGate
                                            ? "NotificationAttentionHelper.buzzBeepBlinkLocked (Anti-Mute On Update, FLAG_INSISTENT safe)"
                                            : "NotificationAttentionHelper.buzzBeepBlinkLocked (Anti-Mute On Update)";
                                        dexModified = true;
                                        System.out.println("    -> [PASS] Hooked buzzBeepBlinkLocked sound & vibration abort race with FcmWakeFilter");
                                    } else {
                                        methods.add(m);
                                    }
                                } else {
                                    System.err.println("    -> [WARNING] sound/vib boolean branch moves or clearSound/clearVibrate context not found in buzzBeepBlinkLocked");
                                    methods.add(m);
                                }
                            } else if (m.getName().equals("isPoliteNotificationFeatureEnabled") && m.getImplementation() != null) {
                                if (methodCallsFcmWakeFilter(m, "shouldBypassAlertRateLimit")) {
                                    System.out.println("    -> [PASS] isPoliteNotificationFeatureEnabled already hooked with FcmWakeFilter (idempotent skip)");
                                    methods.add(m);
                                    result.v14_playsound_unthrottle = true;
                                    result.v14_note = "NotificationAttentionHelper.isPoliteNotificationFeatureEnabled (Politeness Cooldown)";
                                    continue;
                                }
                                // Safely unthrottle Android 15/16+ Notification Cooldown (PolitenessStrategy)
                                // when UNTHROTTLE_ALERT=1, while leaving playSound() 100% stock so Silent/Vibrate,
                                // MIUI DND (QuietUtils), in-call audio focus, and user sound permissions are never bypassed.
                                Method patchedPolite = hookPoliteNotificationFeature(m);
                                if (patchedPolite != null) {
                                    methods.add(patchedPolite);
                                    result.v14_playsound_unthrottle = true;
                                    result.v14_note = "NotificationAttentionHelper.isPoliteNotificationFeatureEnabled (Politeness Cooldown)";
                                    dexModified = true;
                                    System.out.println("    -> [PASS] Hooked NotificationAttentionHelper.isPoliteNotificationFeatureEnabled (Notification Cooldown unthrottle)");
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
                        mergeSpilledWithPriority(classesList, curEntryDexIdx, spilledClasses, spilledOriginDexIdx);
                        dexModified = true;
                        System.out.println("  -> [PASS] Injected " + spilledClasses.size() + " spilled classes into carrier entry " + entryName);
                        spilledClasses.clear();
                    }
                }

                if (dexModified) {
                    int prevSpillSize = spilledClasses.size();
                    byte[] patchedBytes = DexUtils.writeDexWithSpill(
                        workDir, "patched_hyperos3_a16_cn_", entryName, carrierEntryName,
                        classesList, spilledClasses, entryOpcodes,
                        t -> isProtectedClass(t) || duplicateTypes.contains(t) || v1TargetClass.equals(t));
                    for (int si = prevSpillSize; si < spilledClasses.size(); si++) {
                        spilledOriginDexIdx.putIfAbsent(spilledClasses.get(si).getType(), curEntryDexIdx);
                    }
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
                    workDir, "patched_hyperos3_a16_cn_", entryNames, replacementDexMap,
                    carrierClasses, carrierEntryName, detectedOpcodes,
                    t -> isProtectedClass(t) || duplicateTypes.contains(t) || v1TargetClass.equals(t));
            }

            // If carrier entry itself spilled classes, allocate classes(N+1).dex (splitting safely if needed)
            if (!spilledClasses.isEmpty()) {
                DexUtils.writeOverflowDexes(
                    workDir, "patched_hyperos3_a16_cn_", entryNames, replacementDexMap,
                    spilledClasses, null, detectedOpcodes,
                    t -> isProtectedClass(t) || duplicateTypes.contains(t) || v1TargetClass.equals(t));
            }

            if (!targetFound || replacementDexMap.isEmpty()) {
                result.details = "Target class " + v1TargetClass + " not found in services.jar";
                return result;
            }
            if (!wakeHookInjected || (firstBcDexIdx != Integer.MAX_VALUE && !firstBcHooked)) {
                result.details = v1TargetSimple + ".broadcastIntentLockedTraced/broadcastIntentLocked(..., Intent, ...) not found or shadowed copy unpatched in services.jar";
                return result;
            }

            // Release MultiDexContainer backing buffers before repacking to minimize peak heap under -Xmx512m.
            container = null;

            System.out.println("[HyperOS 3.0 / A16 CN services.jar] Repacking with 4-byte DEX alignment...");
            AlignedJarRepacker.repackJar(sourceJar, replacementDexMap, destJar);

            List<String> applied = new ArrayList<>();
            applied.add("1");
            if (result.v5_group_alert_fix) applied.add("5");
            if (result.v7_anti_mute_update) applied.add("7");
            if (result.v14_playsound_unthrottle) applied.add("14");

            result.success = true;
            result.v1_wake_flag = true;
            result.v1_note = firstBcDexIdx != Integer.MAX_VALUE ? firstBcMethodName : v1HookedMethodName;
            result.details = "Vectors " + String.join(", ", applied) + " successfully applied to HyperOS CN services.jar";
            return result;

        } catch (Exception e) {
            result.success = false;
            result.details = "Exception during HyperOS 3.0 A16 CN services.jar patching: " + e.getMessage();
            e.printStackTrace();
            return result;
        }
    }

    private static boolean isProtectedClass(String type) {
        return "Lcom/android/server/am/BroadcastController;".equals(type)
            || "Lcom/android/server/notification/NotificationAttentionHelper;".equals(type)
            || DexUtils.isFcmWakeFilterType(type);
    }

    private static int findPrimaryBroadcastMethodIndex(List<Method> classMethods, String targetMethodName) {
        int primaryIdx = -1;
        int primaryParamCount = -1;
        boolean primaryHasCallingUid = false;
        for (int i = 0; i < classMethods.size(); i++) {
            Method m = classMethods.get(i);
            if (!m.getName().equals(targetMethodName) || m.getImplementation() == null) {
                continue;
            }
            int intentParamIdx = findIntentParamIndex(m);
            int totalRegs = m.getImplementation().getRegisterCount();
            int ownLocals = totalRegs - DexUtils.paramRegCount(m);
            if (intentParamIdx < 0 || ownLocals < 1
                    || DexUtils.paramRegister(m, totalRegs, intentParamIdx) < 0) {
                continue;
            }
            int paramCount = m.getParameterTypes().size();
            int callingUidIdx = DexUtils.findCallingUidParamIndex(m, intentParamIdx);
            boolean hasCallingUid = callingUidIdx >= 0 && ownLocals >= 2
                && DexUtils.paramRegister(m, totalRegs, callingUidIdx) >= 0;
            if (paramCount > primaryParamCount
                    || (paramCount == primaryParamCount && hasCallingUid && !primaryHasCallingUid)) {
                primaryParamCount = paramCount;
                primaryHasCallingUid = hasCallingUid;
                primaryIdx = i;
            }
        }
        return primaryIdx;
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

    private static boolean isInvokeOpcode(Opcode op) {
        return op == Opcode.INVOKE_VIRTUAL || op == Opcode.INVOKE_VIRTUAL_RANGE
            || op == Opcode.INVOKE_DIRECT || op == Opcode.INVOKE_DIRECT_RANGE
            || op == Opcode.INVOKE_STATIC || op == Opcode.INVOKE_STATIC_RANGE
            || op == Opcode.INVOKE_SUPER || op == Opcode.INVOKE_SUPER_RANGE
            || op == Opcode.INVOKE_INTERFACE || op == Opcode.INVOKE_INTERFACE_RANGE;
    }

    private static int findIntentParamIndex(Method m) {
        int pIdx = 0;
        for (CharSequence pt : m.getParameterTypes()) {
            if (pt.toString().equals("Landroid/content/Intent;")) {
                return pIdx;
            }
            pIdx++;
        }
        return -1;
    }

    /**
     * Finds the single {@code if-eqz rPlayed, :skip; iput-object key, this, keyField} pair in buzzBeepBlinkLocked,
     * i.e. the point where the current record takes over the sound / vibration channel. rPlayed is proven true on
     * the fall-through path, so it can be borrowed as scratch and restored with a literal 1.
     * Returns the iput index, or -1 when the shape is not exactly that.
     */
    private static int findAlertOwnerSite(Method m, MutableMethodImplementation mut, String keyField, int recordReg) {
        List<BuilderInstruction> insns = mut.getInstructions();
        int site = -1;
        for (int i = 1; i < insns.size(); i++) {
            BuilderInstruction ins = insns.get(i);
            if (ins.getOpcode() != Opcode.IPUT_OBJECT) continue;
            Reference ref = ((ReferenceInstruction) ins).getReference();
            if (ref instanceof FieldReference && keyField.equals(((FieldReference) ref).getName())) {
                if (site != -1) return -1;
                site = i;
            }
        }
        if (site < 1 || recordReg < 0 || !insns.get(site).getLocation().getLabels().isEmpty()
                || !(insns.get(site - 1) instanceof BuilderInstruction21t)) {
            return -1;
        }
        BuilderInstruction21t guard = (BuilderInstruction21t) insns.get(site - 1);
        int played = guard.getRegisterA();
        TwoRegisterInstruction put = (TwoRegisterInstruction) insns.get(site);
        if (guard.getOpcode() != Opcode.IF_EQZ || guard.getTarget().getLocation().getIndex() == site
                || played == recordReg || played == put.getRegisterA() || played == put.getRegisterB()
                || DexUtils.isInsideTryBlock(mut, site)
                || !DexUtils.isRegisterUnmodifiedBefore(mut, recordReg, site)
                || !isProvenBooleanRegister(m, mut.getRegisterCount(), insns, buildPredecessors(insns),
                        collectCatchHandlers(mut, insns.size()), site - 1, played, 0)) {
            return -1;
        }
        return site;
    }

    private static void injectAlertOwnerNote(Method m, MutableMethodImplementation mut, String keyField, String noteMethod,
                                             int recordReg, MethodReference getFlagsRef) {
        int cur = findAlertOwnerSite(m, mut, keyField, recordReg);
        if (cur < 0) {
            throw new IllegalStateException("alert owner site for " + keyField + " vanished while hooking buzzBeepBlinkLocked");
        }
        int played = ((OneRegisterInstruction) mut.getInstructions().get(cur - 1)).getRegisterA();
        mut.addInstruction(cur++, new BuilderInstruction3rc(Opcode.INVOKE_VIRTUAL_RANGE, recordReg, 1, getFlagsRef));
        mut.addInstruction(cur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, played));
        mut.addInstruction(cur++, new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, played, 1, new ImmutableMethodReference(
            "Lcom/android/server/am/FcmWakeFilter;", noteMethod, Collections.singletonList("I"), "V")));
        mut.addInstruction(cur, played < 16
            ? new BuilderInstruction11n(Opcode.CONST_4, played, 1)
            : new BuilderInstruction21s(Opcode.CONST_16, played, 1));
    }

    private static MethodReference findRecordGetFlagsRef(List<BuilderInstruction> insns) {
        for (BuilderInstruction ins : insns) {
            if (!(ins instanceof ReferenceInstruction) || !isInvokeOpcode(ins.getOpcode())) continue;
            Reference ref = ((ReferenceInstruction) ins).getReference();
            if (ref instanceof MethodReference) {
                MethodReference mr = (MethodReference) ref;
                if ("Lcom/android/server/notification/NotificationRecord;".equals(mr.getDefiningClass())
                        && "getFlags".equals(mr.getName())
                        && mr.getParameterTypes().isEmpty()
                        && "I".equals(mr.getReturnType())) {
                    return mr;
                }
            }
        }
        return null;
    }

    private static List<List<Integer>> buildPredecessors(List<BuilderInstruction> insns) {
        int n = insns.size();
        List<List<Integer>> preds = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            preds.add(new ArrayList<>(2));
        }
        for (int pc = 0; pc < n; pc++) {
            BuilderInstruction ins = insns.get(pc);
            Opcode op = ins.getOpcode();
            if (op.canContinue() && pc + 1 < n) {
                preds.get(pc + 1).add(pc);
            }
            if (ins instanceof BuilderOffsetInstruction) {
                int targetIdx = ((BuilderOffsetInstruction) ins).getTarget().getLocation().getIndex();
                if (op == Opcode.PACKED_SWITCH || op == Opcode.SPARSE_SWITCH) {
                    if (targetIdx >= 0 && targetIdx < n && insns.get(targetIdx) instanceof BuilderSwitchPayload) {
                        BuilderSwitchPayload payload = (BuilderSwitchPayload) insns.get(targetIdx);
                        for (BuilderSwitchElement el : payload.getSwitchElements()) {
                            int caseIdx = el.getTarget().getLocation().getIndex();
                            if (caseIdx >= 0 && caseIdx < n) {
                                preds.get(caseIdx).add(pc);
                            }
                        }
                    }
                } else if (targetIdx >= 0 && targetIdx < n) {
                    preds.get(targetIdx).add(pc);
                }
            }
        }
        return preds;
    }

    private static BitSet collectCatchHandlers(MutableMethodImplementation mut, int insnCount) {
        BitSet handlers = new BitSet(insnCount);
        if (mut != null && mut.getTryBlocks() != null) {
            for (BuilderTryBlock tb : mut.getTryBlocks()) {
                int hIdx = tb.exceptionHandler.getHandler().getLocation().getIndex();
                if (hIdx >= 0 && hIdx < insnCount) {
                    handlers.set(hIdx);
                }
            }
        }
        return handlers;
    }

    private static boolean isBooleanParamRegister(Method m, int totalRegs, int reg) {
        int curReg = totalRegs - DexUtils.paramRegCount(m);
        if (!AccessFlags.STATIC.isSet(m.getAccessFlags())) {
            curReg += 1;
        }
        for (CharSequence pt : m.getParameterTypes()) {
            String t = pt.toString();
            if (curReg == reg) {
                return "Z".equals(t);
            }
            curReg += ("J".equals(t) || "D".equals(t)) ? 2 : 1;
        }
        return false;
    }

    /**
     * Backward CFG type prover: returns true only when every control-flow path reaching {@code startPc}
     * defines {@code reg} via a strict Boolean (Z) producer (Z-returning invoke + move-result,
     * const 0/1, boolean get/instance-of, Z parameter, or chained narrow move from a proven Boolean).
     */
    private static boolean isProvenBooleanRegister(Method m,
                                                   int totalRegs,
                                                   List<BuilderInstruction> insns,
                                                   List<List<Integer>> preds,
                                                   BitSet catchHandlers,
                                                   int startPc,
                                                   int reg,
                                                   int depth) {
        if (depth > 3 || startPc < 0 || startPc >= insns.size()) return false;
        if (catchHandlers.get(startPc)) return false;

        BitSet visited = new BitSet(insns.size());
        Deque<Integer> work = new ArrayDeque<>();
        List<Integer> startPreds = preds.get(startPc);
        if (startPreds.isEmpty()) {
            return isBooleanParamRegister(m, totalRegs, reg);
        }
        for (int p : startPreds) {
            work.add(p);
        }

        boolean foundDef = false;
        int steps = 0;
        while (!work.isEmpty()) {
            int pc = work.poll();
            if (pc < 0 || pc >= insns.size() || visited.get(pc)) continue;
            visited.set(pc);
            if (++steps > 160) return false;

            BuilderInstruction ins = insns.get(pc);
            Opcode op = ins.getOpcode();
            if (ins instanceof OneRegisterInstruction && op.setsRegister()) {
                int rA = ((OneRegisterInstruction) ins).getRegisterA();
                if (op.setsWideRegister() && (rA == reg || rA + 1 == reg)) {
                    return false;
                }
                if (rA == reg) {
                    if (!isBooleanDefAt(m, totalRegs, insns, preds, catchHandlers, pc, depth)) {
                        return false;
                    }
                    foundDef = true;
                    continue;
                }
            }

            if (catchHandlers.get(pc)) {
                return false;
            }
            List<Integer> pcPreds = preds.get(pc);
            if (pcPreds.isEmpty()) {
                if (!isBooleanParamRegister(m, totalRegs, reg)) {
                    return false;
                }
                foundDef = true;
            } else {
                for (int p : pcPreds) {
                    if (!visited.get(p)) {
                        work.add(p);
                    }
                }
            }
        }
        return foundDef;
    }

    private static boolean isBooleanDefAt(Method m,
                                          int totalRegs,
                                          List<BuilderInstruction> insns,
                                          List<List<Integer>> preds,
                                          BitSet catchHandlers,
                                          int defPc,
                                          int depth) {
        BuilderInstruction ins = insns.get(defPc);
        Opcode op = ins.getOpcode();
        if (op == Opcode.MOVE_RESULT) {
            if (defPc <= 0) return false;
            BuilderInstruction prev = insns.get(defPc - 1);
            if (!isInvokeOpcode(prev.getOpcode()) || !(prev instanceof ReferenceInstruction)) return false;
            Reference ref = ((ReferenceInstruction) prev).getReference();
            return (ref instanceof MethodReference) && "Z".equals(((MethodReference) ref).getReturnType());
        }
        if ((op == Opcode.CONST_4 || op == Opcode.CONST_16) && ins instanceof NarrowLiteralInstruction) {
            int lit = ((NarrowLiteralInstruction) ins).getNarrowLiteral();
            return lit == 0 || lit == 1;
        }
        if (op == Opcode.IGET_BOOLEAN || op == Opcode.SGET_BOOLEAN
                || op == Opcode.AGET_BOOLEAN || op == Opcode.INSTANCE_OF) {
            return true;
        }
        if ((op == Opcode.MOVE || op == Opcode.MOVE_FROM16 || op == Opcode.MOVE_16)
                && ins instanceof TwoRegisterInstruction) {
            int srcReg = ((TwoRegisterInstruction) ins).getRegisterB();
            return isProvenBooleanRegister(m, totalRegs, insns, preds, catchHandlers, defPc, srcReg, depth + 1);
        }
        return false;
    }

    /**
     * Prepends an UNTHROTTLE_ALERT guard to NotificationAttentionHelper.isPoliteNotificationFeatureEnabled(NotificationRecord)Z:
     *   if (record != null && record.getSbn() != null
     *           && FcmWakeFilter.shouldBypassAlertRateLimit(record.getSbn().getPackageName())) return false;
     * Disables Android 15/16+ Notification Cooldown muting/attenuation ONLY for allowed packages when
     * UNTHROTTLE_ALERT=1, without ever touching Silent/Vibrate, MIUI DND, in-call focus, or user sound perms.
     */
    private static Method hookPoliteNotificationFeature(Method m) {
        if (!"Z".equals(m.getReturnType()) || m.getParameterTypes().size() != 1
                || !DexUtils.paramTypeIs(m, 0, "Lcom/android/server/notification/NotificationRecord;")) {
            return null;
        }
        MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
        int totalRegs = mut.getRegisterCount();
        int locals = totalRegs - DexUtils.paramRegCount(m);
        int recordReg = DexUtils.paramRegister(m, totalRegs, 0);
        if (locals < 1 || recordReg < 0 || DexUtils.isInsideTryBlock(mut, 0)) {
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
        mut.addInstruction(cur++, new BuilderInstruction22x(Opcode.MOVE_OBJECT_FROM16, 0, recordReg));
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

    private static boolean isRegisterDeadAt(MutableMethodImplementation mut, int startIdx, int reg) {
        return DexUtils.isRegisterDeadAt(mut, startIdx, reg);
    }

    private static boolean canHookClearGate(MutableMethodImplementation mut,
                                            List<BuilderInstruction> insns,
                                            int clearIdx,
                                            int condReg) {
        if (clearIdx < 2 || clearIdx + 1 >= insns.size()) return false;
        if (condReg < 0 || condReg >= 256) return false;
        BuilderInstruction clearIns = insns.get(clearIdx);
        if (!isInvokeOpcode(clearIns.getOpcode()) || !(clearIns instanceof ReferenceInstruction)
                || !(((ReferenceInstruction) clearIns).getReference() instanceof MethodReference)) {
            return false;
        }
        if (!clearIns.getLocation().getLabels().isEmpty()) return false;
        if (!insns.get(clearIdx - 1).getLocation().getLabels().isEmpty()) return false;
        if (DexUtils.isInsideTryBlock(mut, clearIdx)) return false;
        BuilderInstruction g1 = insns.get(clearIdx - 2);
        BuilderInstruction g2 = insns.get(clearIdx - 1);
        if (!(g1 instanceof BuilderInstruction21t) || !(g2 instanceof BuilderInstruction21t)) return false;
        BuilderInstruction21t b1 = (BuilderInstruction21t) g1;
        BuilderInstruction21t b2 = (BuilderInstruction21t) g2;
        Opcode op1 = b1.getOpcode();
        Opcode op2 = b2.getOpcode();
        if ((op1 != Opcode.IF_EQZ && op1 != Opcode.IF_NEZ) || (op2 != Opcode.IF_EQZ && op2 != Opcode.IF_NEZ)) {
            return false;
        }
        int skipIdx = clearIdx + 1;
        if (b1.getTarget().getLocation().getIndex() != skipIdx
                || b2.getTarget().getLocation().getIndex() != skipIdx) {
            return false;
        }
        boolean checksCondReg = (op1 == Opcode.IF_EQZ && b1.getRegisterA() == condReg)
            || (op2 == Opcode.IF_EQZ && b2.getRegisterA() == condReg);
        if (!checksCondReg) return false;
        return isRegisterDeadAt(mut, clearIdx, condReg);
    }

    private static boolean isUsedAsBooleanBranch(List<BuilderInstruction> insns, int moveIdx, int dstReg, int limitIdx) {
        int end = Math.min(insns.size(), limitIdx);
        for (int i = moveIdx + 1; i < end; i++) {
            BuilderInstruction ins = insns.get(i);
            Opcode op = ins.getOpcode();
            if (ins instanceof BuilderInstruction21t
                    && (op == Opcode.IF_EQZ || op == Opcode.IF_NEZ)
                    && ((BuilderInstruction21t) ins).getRegisterA() == dstReg) {
                return true;
            }
            if (ins instanceof OneRegisterInstruction && op.setsRegister()
                    && !op.name().endsWith("_2ADDR")) {
                int regA = ((OneRegisterInstruction) ins).getRegisterA();
                if (regA == dstReg || (DexUtils.isWideOpReg(op, 0) && regA + 1 == dstReg)) {
                    return false;
                }
            }
        }
        return false;
    }

    /**
     * In shouldMuteNotificationLocked, routes two stock decisions through FcmWakeFilter:
     *   suppressAlertingDueToGrouping() -> FcmWakeFilter.shouldSuppressGrouping(Z)Z   (GROUP_ALERT_BYPASS)
     *   isAlertRateLimited(pkg)         -> FcmWakeFilter.filterAlertRateLimited(ZLjava/lang/String;)Z (UNTHROTTLE_ALERT)
     * Each wrap rewrites only the register the stock code just produced, right after its
     * move-result, so no other mute reason (DND, only-alert-once, silent) is touched.
     * Returns null when neither site can be wrapped safely.
     */
    private static Method wrapMuteReasons(Method m, String[] noteOut) {
        MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
        List<BuilderInstruction> insns = mut.getInstructions();
        int groupIdx = -1, groupReg = -1, rateIdx = -1, rateReg = -1, ratePkgReg = -1;
        for (int i = 0; i + 1 < insns.size(); i++) {
            BuilderInstruction ins = insns.get(i);
            boolean is35c = ins instanceof BuilderInstruction35c;
            boolean is3rc = ins instanceof BuilderInstruction3rc;
            if (!is35c && !is3rc) continue;
            Reference ref = ((ReferenceInstruction) ins).getReference();
            if (!(ref instanceof MethodReference)) continue;
            MethodReference mr = (MethodReference) ref;
            BuilderInstruction next = insns.get(i + 1);
            if (next.getOpcode() != Opcode.MOVE_RESULT) continue;
            int resReg = ((OneRegisterInstruction) next).getRegisterA();
            if (resReg < 0 || resReg >= 256) continue;
            if (groupIdx == -1 && mr.getName().equals("suppressAlertingDueToGrouping")
                    && mr.getReturnType().equals("Z") && mr.getParameterTypes().isEmpty()) {
                if (!DexUtils.isInsideTryBlock(mut, i + 2)) {
                    groupIdx = i + 1;
                    groupReg = resReg;
                } else {
                    System.err.println("    -> [SKIP] suppressAlertingDueToGrouping wrap site (idx=" + (i + 2)
                        + ") is inside a try block; skipping to avoid ART VerifyError");
                }
            } else if (rateIdx == -1 && mr.getName().equals("isAlertRateLimited") && mr.getReturnType().equals("Z")
                    && mr.getParameterTypes().size() == 1
                    && mr.getParameterTypes().get(0).toString().equals("Ljava/lang/String;")) {
                int regCount = is35c ? ((BuilderInstruction35c) ins).getRegisterCount() : ((BuilderInstruction3rc) ins).getRegisterCount();
                int pkgReg = is35c ? ((BuilderInstruction35c) ins).getRegisterD() : (((BuilderInstruction3rc) ins).getStartRegister() + 1);
                // Guard resReg != pkgReg: if move-result overwrote the dead String pkg register with a boolean,
                // passing {resReg, pkgReg} to filterAlertRateLimited(Z, String) would trigger ART VerifyError.
                boolean canCall = regCount == 2 && resReg != pkgReg
                    && ((resReg < 16 && pkgReg < 16) || (pkgReg == resReg + 1));
                if (canCall && !DexUtils.isInsideTryBlock(mut, i + 2)) {
                    rateIdx = i + 1;
                    rateReg = resReg;
                    ratePkgReg = pkgReg;
                } else if (canCall) {
                    System.err.println("    -> [SKIP] isAlertRateLimited wrap site (idx=" + (i + 2)
                        + ") is inside a try block; skipping to avoid ART VerifyError");
                } else if (resReg == pkgReg) {
                    System.err.println("    -> [SKIP] isAlertRateLimited reuses pkg register v" + pkgReg
                        + " for move-result; skipping wrapper to avoid ART VerifyError");
                }
            }
        }
        if (groupIdx == -1 && rateIdx == -1) return null;
        ImmutableMethodReference groupRef = new ImmutableMethodReference(
            "Lcom/android/server/am/FcmWakeFilter;", "shouldSuppressGrouping",
            Collections.singletonList("Z"), "Z");
        ImmutableMethodReference rateRef = new ImmutableMethodReference(
            "Lcom/android/server/am/FcmWakeFilter;", "filterAlertRateLimited",
            Arrays.asList("Z", "Ljava/lang/String;"), "Z");
        // Insert at the higher index first so the lower one stays valid.
        int[][] sites = groupIdx > rateIdx
            ? new int[][] { {groupIdx, groupReg, -1}, {rateIdx, rateReg, ratePkgReg} }
            : new int[][] { {rateIdx, rateReg, ratePkgReg}, {groupIdx, groupReg, -1} };
        boolean wrappedGroup = false;
        boolean wrappedRate = false;
        for (int[] site : sites) {
            if (site[0] == -1) continue;
            boolean isRate = site[2] >= 0;
            BuilderInstruction call;
            if (isRate) {
                call = (site[1] < 16 && site[2] < 16)
                    ? new BuilderInstruction35c(Opcode.INVOKE_STATIC, 2, site[1], site[2], 0, 0, 0, rateRef)
                    : new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, site[1], 2, rateRef);
            } else {
                call = site[1] < 16
                    ? new BuilderInstruction35c(Opcode.INVOKE_STATIC, 1, site[1], 0, 0, 0, 0, groupRef)
                    : new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, site[1], 1, groupRef);
            }
            mut.addInstruction(site[0] + 1, call);
            mut.addInstruction(site[0] + 2, new BuilderInstruction11x(Opcode.MOVE_RESULT, site[1]));
            if (isRate) wrappedRate = true;
            else wrappedGroup = true;
            System.out.println("    -> [PASS] Wrapped " + (isRate ? "isAlertRateLimited" : "suppressAlertingDueToGrouping")
                + " result (v" + site[1] + ") with FcmWakeFilter");
        }
        if (noteOut != null && noteOut.length > 0) {
            if (wrappedGroup && wrappedRate) {
                noteOut[0] = "Group Alert & Rate-Limit Filters";
            } else if (wrappedGroup) {
                noteOut[0] = "Group Alert Filter";
            } else {
                noteOut[0] = "Rate-Limit Filter";
            }
        }
        return new ImmutableMethod(
            m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
            m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut);
    }
}
