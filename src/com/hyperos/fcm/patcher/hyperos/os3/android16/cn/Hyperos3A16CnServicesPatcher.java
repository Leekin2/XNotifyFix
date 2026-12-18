package com.hyperos.fcm.patcher.hyperos.os3.android16.cn;

import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.builder.BuilderInstruction;
import com.android.tools.smali.dexlib2.builder.Label;
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11n;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11x;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction21t;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction22x;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction35c;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction3rc;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MultiDexContainer;
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction;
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

            List<ClassDef> fcmFilterClassDefs = DexUtils.findClassesByPrefix(patcherJar, "Lcom/android/server/am/FcmWakeFilter;");
            if (!fcmFilterClassDefs.isEmpty()) {
                System.out.println("  -> [FOUND] Located " + fcmFilterClassDefs.size() + " FcmWakeFilter ClassDef(s) in patcher engine");
            } else {
                System.out.println("  -> [WARNING] FcmWakeFilter ClassDef not found in patcher engine");
            }

            String carrierEntryName = DexUtils.selectCarrierDexEntry(container);
            System.out.println("  -> [DEX-GUARD] Designated carrier entry for FcmWakeFilter: " + carrierEntryName);

            Map<String, byte[]> replacementDexMap = new HashMap<>();
            List<ClassDef> spilledClasses = new ArrayList<>();
            Opcodes detectedOpcodes = null;
            boolean targetFound = false;
            boolean wakeHookInjected = false;
            String v1HookedMethodName = "BroadcastController.broadcastIntentLockedTraced";
            int firstBcDexIdx = Integer.MAX_VALUE;
            boolean firstBcHooked = false;
            int bcOccurrences = 0;

            // Process carrier entry last among existing entries so spilled classes land cleanly in it.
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

                    if (type.equals("Lcom/android/server/am/BroadcastController;")) {
                        targetFound = true;
                        bcOccurrences++;
                        int curDexIdx = DexUtils.parseDexIndex(entryName);
                        if (bcOccurrences > 1) {
                            System.out.println("  -> [WARNING] Duplicate BroadcastController found in " + entryName
                                + " (ported ROM shadowing risk; ART loads lowest-index DEX first)");
                        } else {
                            System.out.println("  -> Located BroadcastController in " + entryName);
                        }

                        // Prefer broadcastIntentLockedTraced; fall back to broadcastIntentLocked on early HyperOS 1.0 (A14).
                        boolean hasTracedMethod = false;
                        for (Method m : cd.getMethods()) {
                            if (m.getName().equals("broadcastIntentLockedTraced") && m.getImplementation() != null) {
                                hasTracedMethod = true;
                                break;
                            }
                        }
                        String targetMethodName = hasTracedMethod ? "broadcastIntentLockedTraced" : "broadcastIntentLocked";
                        boolean hookedInThisClass = false;

                        List<Method> classMethods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            classMethods.add(m);
                        }

                        // Select only the primary (highest parameter count, callingUid-preferred) overload
                        // so delegating wrapper overloads never double-invoke FcmWakeFilter.applyFlags.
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
                            boolean hasCallingUid = DexUtils.findCallingUidParamIndex(m, intentParamIdx) >= 0;
                            if (paramCount > primaryParamCount
                                    || (paramCount == primaryParamCount && hasCallingUid && !primaryHasCallingUid)) {
                                primaryParamCount = paramCount;
                                primaryHasCallingUid = hasCallingUid;
                                primaryIdx = i;
                            }
                        }

                        List<Method> methods = new ArrayList<>(classMethods.size());
                        for (int i = 0; i < classMethods.size(); i++) {
                            Method m = classMethods.get(i);
                            if (i == primaryIdx) {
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
                                v1HookedMethodName = "BroadcastController." + targetMethodName;
                            } else {
                                methods.add(m);
                            }
                        }

                        if (curDexIdx < firstBcDexIdx) {
                            firstBcDexIdx = curDexIdx;
                            firstBcHooked = hookedInThisClass;
                        }

                        classesList.add(new ImmutableClassDef(
                            cd.getType(), cd.getAccessFlags(), cd.getSuperclass(), cd.getInterfaces(),
                            cd.getSourceFile(), cd.getAnnotations(), cd.getFields(), methods));
                    } else if (type.equals("Lcom/android/server/notification/NotificationAttentionHelper;")) {
                        System.out.println("  -> Located NotificationAttentionHelper in " + entryName);

                        List<Method> methods = new ArrayList<>();
                        for (Method m : cd.getMethods()) {
                            if (m.getName().equals("shouldMuteNotificationLocked") && m.getImplementation() != null) {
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
                                MutableMethodImplementation mut = new MutableMethodImplementation(m.getImplementation());
                                List<BuilderInstruction> insns = mut.getInstructions();

                                int soundKeyIdx = -1;
                                int vibKeyIdx = -1;
                                int clearSoundIdx = -1;
                                int clearVibIdx = -1;

                                for (int i = 0; i < insns.size(); i++) {
                                    BuilderInstruction ins = insns.get(i);
                                    if (!(ins instanceof ReferenceInstruction)) continue;
                                    String str = ((ReferenceInstruction) ins).getReference().toString();
                                    if (soundKeyIdx == -1 && str.contains("mSoundNotificationKey")) {
                                        soundKeyIdx = i;
                                    } else if (soundKeyIdx >= 0 && vibKeyIdx == -1 && str.contains("mVibrateNotificationKey")) {
                                        vibKeyIdx = i;
                                    }
                                    if (soundKeyIdx >= 0 && str.contains("clearSoundLocked")) {
                                        clearSoundIdx = i;
                                    }
                                    if (vibKeyIdx >= 0 && str.contains("clearVibrateLocked")) {
                                        clearVibIdx = i;
                                    }
                                }

                                boolean hasClearSound = soundKeyIdx >= 0 && clearSoundIdx > soundKeyIdx;
                                boolean hasClearVib = vibKeyIdx > soundKeyIdx && clearVibIdx > vibKeyIdx;
                                int soundMoveIdx = -1;
                                int dstRegSound = -1;
                                int vibMoveIdx = -1;
                                int dstRegVib = -1;

                                if (hasClearSound && hasClearVib) {
                                    // Locate the move after mSoundNotificationKey (before mVibrateNotificationKey)
                                    // whose dst register survives into a boolean branch before clearSoundLocked().
                                    // This skips intermediate D8/R8 ternary scratch moves (e.g. HyperOS 4 v9 -> v16).
                                    for (int i = soundKeyIdx + 1; i < vibKeyIdx; i++) {
                                        BuilderInstruction ins = insns.get(i);
                                        Opcode op = ins.getOpcode();
                                        if (ins instanceof TwoRegisterInstruction
                                                && (op == Opcode.MOVE_FROM16 || op == Opcode.MOVE || op == Opcode.MOVE_16)) {
                                            int dst = ((TwoRegisterInstruction) ins).getRegisterA();
                                            if (dst >= 0 && dst < 256 && isUsedAsBooleanBranch(insns, i, dst, clearSoundIdx)) {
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
                                            if (dst >= 0 && dst < 256 && dst != dstRegSound
                                                    && isUsedAsBooleanBranch(insns, i, dst, clearVibIdx)) {
                                                vibMoveIdx = i;
                                                dstRegVib = dst;
                                                break;
                                            }
                                        }
                                    }
                                }

                                if (hasClearSound && hasClearVib && soundMoveIdx != -1 && vibMoveIdx != -1 && soundMoveIdx < vibMoveIdx) {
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
                                    boolean canCheckInsistent = recordReg >= 0 && recordReg < 256
                                        && getFlagsRef != null
                                        && isRegisterUnmodifiedBefore(insns, Math.max(clearSoundIdx, clearVibIdx), recordReg);

                                    if (canHookClearGate(mut, insns, clearSoundIdx, dstRegSound)
                                            && canHookClearGate(mut, insns, clearVibIdx, dstRegVib)) {
                                        // Preferred exact gate hook: runs ONLY when wasSound && !hasValidSound
                                        // (just before clearSoundLocked / clearVibrateLocked), preserving FLAG_INSISTENT (4)
                                        // so looping alarms/calls can still be stopped by silent updates.
                                        Label skipVibLabel = mut.newLabelForIndex(clearVibIdx + 1);
                                        Label skipSoundLabel = mut.newLabelForIndex(clearSoundIdx + 1);

                                        if (canCheckInsistent) {
                                            System.out.println("    -> Injecting FLAG_INSISTENT-aware FcmWakeFilter.shouldCancelEffectsOnUpdate at clearSound/clearVibrate gates (clearSoundIdx="
                                                + clearSoundIdx + " cond=v" + dstRegSound + ", clearVibIdx=" + clearVibIdx + " cond=v" + dstRegVib + ", rec=v" + recordReg + ")");
                                            // Insert higher index (clearVibrateLocked) first so clearSoundIdx stays valid.
                                            int vCur = clearVibIdx;
                                            mut.addInstruction(vCur++, new BuilderInstruction3rc(Opcode.INVOKE_VIRTUAL_RANGE, recordReg, 1, getFlagsRef));
                                            mut.addInstruction(vCur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, dstRegVib));
                                            mut.addInstruction(vCur++, new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, dstRegVib, 1, wrapFlagsRef));
                                            mut.addInstruction(vCur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, dstRegVib));
                                            mut.addInstruction(vCur++, new BuilderInstruction21t(Opcode.IF_EQZ, dstRegVib, skipVibLabel));

                                            int sCur = clearSoundIdx;
                                            mut.addInstruction(sCur++, new BuilderInstruction3rc(Opcode.INVOKE_VIRTUAL_RANGE, recordReg, 1, getFlagsRef));
                                            mut.addInstruction(sCur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, dstRegSound));
                                            mut.addInstruction(sCur++, new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, dstRegSound, 1, wrapFlagsRef));
                                            mut.addInstruction(sCur++, new BuilderInstruction11x(Opcode.MOVE_RESULT, dstRegSound));
                                            mut.addInstruction(sCur++, new BuilderInstruction21t(Opcode.IF_EQZ, dstRegSound, skipSoundLabel));
                                        } else {
                                            System.out.println("    -> Injecting FcmWakeFilter.shouldCancelEffectsOnUpdate at clearSound/clearVibrate gates (clearSoundIdx="
                                                + clearSoundIdx + " cond=v" + dstRegSound + ", clearVibIdx=" + clearVibIdx + " cond=v" + dstRegVib + ")");
                                            mut.addInstruction(clearVibIdx, new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, dstRegVib, 1, wrapBoolRef));
                                            mut.addInstruction(clearVibIdx + 1, new BuilderInstruction11x(Opcode.MOVE_RESULT, dstRegVib));
                                            mut.addInstruction(clearVibIdx + 2, new BuilderInstruction21t(Opcode.IF_EQZ, dstRegVib, skipVibLabel));

                                            mut.addInstruction(clearSoundIdx, new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, dstRegSound, 1, wrapBoolRef));
                                            mut.addInstruction(clearSoundIdx + 1, new BuilderInstruction11x(Opcode.MOVE_RESULT, dstRegSound));
                                            mut.addInstruction(clearSoundIdx + 2, new BuilderInstruction21t(Opcode.IF_EQZ, dstRegSound, skipSoundLabel));
                                        }
                                    } else {
                                        System.out.println("    -> Injecting FcmWakeFilter.shouldCancelEffectsOnUpdate into buzzBeepBlinkLocked (soundIdx="
                                            + soundMoveIdx + " dst=v" + dstRegSound + ", vibIdx=" + vibMoveIdx + " dst=v" + dstRegVib + ")");

                                        // Fallback: hook AFTER each move on dstReg (registerA) using INVOKE_STATIC_RANGE (3rc)
                                        // Insert higher index (vib) first so soundMoveIdx stays valid.
                                        mut.addInstruction(vibMoveIdx + 1, new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, dstRegVib, 1, wrapBoolRef));
                                        mut.addInstruction(vibMoveIdx + 2, new BuilderInstruction11x(Opcode.MOVE_RESULT, dstRegVib));

                                        mut.addInstruction(soundMoveIdx + 1, new BuilderInstruction3rc(Opcode.INVOKE_STATIC_RANGE, dstRegSound, 1, wrapBoolRef));
                                        mut.addInstruction(soundMoveIdx + 2, new BuilderInstruction11x(Opcode.MOVE_RESULT, dstRegSound));
                                    }

                                    methods.add(new ImmutableMethod(
                                        m.getDefiningClass(), m.getName(), m.getParameters(), m.getReturnType(),
                                        m.getAccessFlags(), m.getAnnotations(), m.getHiddenApiRestrictions(), mut));
                                    result.v7_anti_mute_update = true;
                                    result.v7_note = canCheckInsistent
                                        ? "NotificationAttentionHelper.buzzBeepBlinkLocked (Anti-Mute On Update, FLAG_INSISTENT safe)"
                                        : "NotificationAttentionHelper.buzzBeepBlinkLocked (Anti-Mute On Update)";
                                    dexModified = true;
                                    System.out.println("    -> [PASS] Hooked buzzBeepBlinkLocked sound & vibration abort race with FcmWakeFilter");
                                } else {
                                    System.err.println("    -> [WARNING] sound/vib boolean branch moves or clearSound/clearVibrate context not found in buzzBeepBlinkLocked");
                                    methods.add(m);
                                }
                            } else if (m.getName().equals("isPoliteNotificationFeatureEnabled") && m.getImplementation() != null) {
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
                        classesList.addAll(spilledClasses);
                        dexModified = true;
                        System.out.println("  -> [PASS] Injected " + spilledClasses.size() + " spilled classes into carrier entry " + entryName);
                        spilledClasses.clear();
                    }
                }

                if (dexModified) {
                    byte[] patchedBytes = DexUtils.writeDexWithSpill(
                        workDir, "patched_hyperos3_a16_cn_", entryName, carrierEntryName,
                        classesList, spilledClasses, entryOpcodes, Hyperos3A16CnServicesPatcher::isProtectedClass);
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
                    carrierClasses, carrierEntryName, detectedOpcodes, Hyperos3A16CnServicesPatcher::isProtectedClass);
            }

            // If carrier entry itself spilled classes, allocate classes(N+1).dex (splitting safely if needed)
            if (!spilledClasses.isEmpty()) {
                DexUtils.writeOverflowDexes(
                    workDir, "patched_hyperos3_a16_cn_", entryNames, replacementDexMap,
                    spilledClasses, null, detectedOpcodes, Hyperos3A16CnServicesPatcher::isProtectedClass);
            }

            if (!targetFound || replacementDexMap.isEmpty()) {
                result.details = "Target class Lcom/android/server/am/BroadcastController; not found in services.jar";
                return result;
            }
            if (!wakeHookInjected || (firstBcDexIdx != Integer.MAX_VALUE && !firstBcHooked)) {
                result.details = "BroadcastController.broadcastIntentLockedTraced/broadcastIntentLocked(..., Intent, ...) not found or shadowed copy unpatched in services.jar";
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
            result.v1_note = v1HookedMethodName;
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

    private static MethodReference findRecordGetFlagsRef(List<BuilderInstruction> insns) {
        for (BuilderInstruction ins : insns) {
            if (!(ins instanceof ReferenceInstruction)) continue;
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

    private static boolean isRegisterUnmodifiedBefore(List<BuilderInstruction> insns, int limitIdx, int reg) {
        int end = Math.min(insns.size(), limitIdx);
        for (int i = 0; i < end; i++) {
            BuilderInstruction ins = insns.get(i);
            Opcode op = ins.getOpcode();
            if (ins instanceof OneRegisterInstruction && op.setsRegister()) {
                int rA = ((OneRegisterInstruction) ins).getRegisterA();
                if (rA == reg || (op.setsWideRegister() && rA + 1 == reg)) {
                    return false;
                }
            }
        }
        return true;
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
        if (!insns.get(clearIdx).getLocation().getLabels().isEmpty()) return false;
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
                groupIdx = i + 1;
                groupReg = resReg;
            } else if (rateIdx == -1 && mr.getName().equals("isAlertRateLimited") && mr.getReturnType().equals("Z")
                    && mr.getParameterTypes().size() == 1
                    && mr.getParameterTypes().get(0).toString().equals("Ljava/lang/String;")) {
                int regCount = is35c ? ((BuilderInstruction35c) ins).getRegisterCount() : ((BuilderInstruction3rc) ins).getRegisterCount();
                int pkgReg = is35c ? ((BuilderInstruction35c) ins).getRegisterD() : (((BuilderInstruction3rc) ins).getStartRegister() + 1);
                // Guard resReg != pkgReg: if move-result overwrote the dead String pkg register with a boolean,
                // passing {resReg, pkgReg} to filterAlertRateLimited(Z, String) would trigger ART VerifyError.
                boolean canCall = regCount == 2 && resReg != pkgReg
                    && ((resReg < 16 && pkgReg < 16) || (pkgReg == resReg + 1));
                if (canCall) {
                    rateIdx = i + 1;
                    rateReg = resReg;
                    ratePkgReg = pkgReg;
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
