package app.crimera.patches.newx.misc.customsharingdomain

import app.crimera.bytecode.RegisterLimit
import app.crimera.bytecode.Target
import app.crimera.bytecode.insertHook
import app.crimera.bytecode.methodReference
import app.crimera.patches.common.requireExactlyOne
import app.crimera.patches.common.scopedMatchAll
import app.crimera.patches.newx.settings.Categories
import app.crimera.patches.newx.settings.newXToggle
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.newx.utils.Constants.SETTINGS_REGISTRY_DESCRIPTOR
import app.crimera.patches.newx.utils.unsupportedOnMount
import app.crimera.patches.settings.settingStrings
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefByOrNull
import app.morphe.patcher.patch.patch
import app.morphe.patcher.string
import app.morphe.patcher.util.getReference
import app.morphe.patcher.util.registersUsed
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference

private const val SHARE_API = "Lcom/x/share/api/"
private const val SHARE_IMPL = "Lcom/x/share/impl/"

private val shareMenuArgs = Fingerprint(
    definingClass = SHARE_API,
    name = "toString",
    filters = listOf(string("ShareArgs(shareItem=")),
)

private val systemShareArgs = Fingerprint(
    definingClass = SHARE_API,
    name = "toString",
    filters = listOf(string("SystemShareArgs(shareItem=")),
)

private val sharePost = Fingerprint(
    definingClass = SHARE_API,
    name = "toString",
    filters = listOf(string("SharePost(post=")),
)

@Suppress("unused")
val newXDirectSystemSharePatch = patch(
    name = "NewX: Open system share directly",
    description = "Opens Android's share panel directly from a post's Share button when enabled.",
) {
    unsupportedOnMount()
    compatibleWith(
        COMPATIBILITY_NEW_X.excluding(
            *COMPATIBILITY_NEW_X.targets.map { it.version }.filter { it != "12.55.0-alpha.03" }.toTypedArray(),
        ),
    )
    category("NewX patches")

    val directShare = newXToggle(
        id = "newx.links.direct_system_share",
        category = Categories.LINKS,
        strings = settingStrings("piko_newx_direct_system_share_title", summary = "piko_newx_direct_system_share_summary"),
        order = 530,
        defaultValue = false,
    )

    execute {
        val menuType = requireExactlyOne("NewX share menu arguments", shareMenuArgs.scopedMatchAll()).originalClassDef.type
        val systemType = requireExactlyOne("NewX system share arguments", systemShareArgs.scopedMatchAll()).originalClassDef.type
        val handler = requireExactlyOne(
            "NewX post share button event handler",
            Fingerprint(
                definingClass = "Lcom/x/inlineactionbar/",
                returnType = "V",
                filters = listOf(
                    methodCall(definingClass = menuType, name = "<init>"),
                    methodCall(definingClass = systemType, name = "<init>"),
                ),
            ).scopedMatchAll(),
        ).method
        val code = handler.instructions
        val menuCall = requireExactlyOne("NewX share menu constructor call", code.withIndex().filter {
            it.value.getReference<MethodReference>()?.let { call ->
                call.definingClass == menuType && call.name == "<init>"
            } == true
        })
        val menuConstructor = requireNotNull(menuCall.value.getReference<MethodReference>())
        val systemConstructor = requireExactlyOne("NewX native system share constructor", code.mapNotNull {
            it.getReference<MethodReference>()?.takeIf { call ->
                call.definingClass == systemType && call.name == "<init>" &&
                    call.parameterTypes.map(CharSequence::toString) ==
                    menuConstructor.parameterTypes.take(2).map(CharSequence::toString)
            }
        })
        val systemCall = requireExactlyOne("NewX native system share dispatch", code.withIndex().filter {
            it.value.opcode == Opcode.INVOKE_VIRTUAL &&
                it.value.getReference<MethodReference>()?.let { call ->
                    call.definingClass.startsWith(SHARE_IMPL) &&
                        call.parameterTypes.map(CharSequence::toString) == listOf(systemType) &&
                        call.returnType == "V"
                } == true
        })
        val dispatch = requireNotNull(systemCall.value.getReference<MethodReference>())
        val presenterType = handler.parameterTypes.first().toString()
        val presenter = requireNotNull(classDefByOrNull(presenterType))
        val launcherClass = requireNotNull(classDefByOrNull(dispatch.definingClass))
        val launcherField = requireExactlyOne("NewX post presenter system share launcher", presenter.fields.filter {
            it.type in launcherClass.interfaces
        })
        val scribeField = requireExactlyOne("NewX post presenter share metadata", presenter.fields.filter {
            it.type == menuConstructor.parameterTypes[1].toString()
        })

        val menuAllocation = requireExactlyOne("NewX share menu allocation", code.withIndex().filter {
            it.index < menuCall.index &&
                it.value.opcode == Opcode.NEW_INSTANCE && it.value.getReference<TypeReference>()?.type == menuType
        })
        val postType = requireExactlyOne("NewX post share item", sharePost.scopedMatchAll()).originalClassDef.type
        val postCall = requireExactlyOne("NewX share menu post constructor", code.withIndex().filter {
            it.index in (menuAllocation.index + 1) until menuCall.index &&
                it.value.getReference<MethodReference>()?.let { call ->
                    call.definingClass == postType && call.name == "<init>"
                } == true
        })
        val postRegister = postCall.value.registersUsed.first()
        val injectionIndex = postCall.index + 1
        // The menu reads the remaining share options from the presenter just after it builds
        // the post payload. Reuse that receiver and payload for the native dispatcher.
        val presenterRead = code[injectionIndex] as? TwoRegisterInstruction
        if (presenterRead?.opcode != Opcode.IGET_OBJECT ||
            presenterRead.getReference<FieldReference>()?.definingClass != presenterType
        ) {
            throw PatchException("NewX share menu lost its post presenter at the share dispatch")
        }
        val presenterRegister = presenterRead.registerB

        handler.insertHook(
            index = injectionIndex,
            excludedRegisters = listOf(presenterRegister, postRegister),
            relocateBranchTargets = false,
        ) {
            val launcher = scratchRegister(RegisterLimit.FOUR_BIT)
            constString(launcher, directShare.id)
            invokeStatic(methodReference("$SETTINGS_REGISTRY_DESCRIPTOR->getBooleanOrDefault(Ljava/lang/String;)Z"), launcher)
            moveResult(launcher, "Z")
            ifEqz(launcher, Target.Original)

            val args = scratchRegister(RegisterLimit.FOUR_BIT)
            val post = scratchRegister(RegisterLimit.FOUR_BIT)
            val scribe = scratchRegister(RegisterLimit.FOUR_BIT)
            move(args, presenterRegister, presenterType)
            iget(launcher, args, launcherField)
            checkCast(launcher, dispatch.definingClass)
            iget(scribe, args, scribeField)
            move(post, postRegister, postType)
            newInstance(args, systemType)
            invokeDirect(systemConstructor, args, post, scribe)
            invokeVirtual(dispatch, launcher, args)
            returnVoid()
        }
    }
}
