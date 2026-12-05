package ee.schimke.composeai.simulator.hook;

import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * ASM9 bytecode rewriter that instruments methods matching {@link MethodHookRegistry} rules.
 *
 * <p>Prepends a small prologue before the method body that invokes {@link
 * MethodHookRegistry#beforeCall(String, Object, Object[])}. If the returned {@link
 * MethodHookRegistry.HookDecision#shouldReturn} is {@code true}, the method immediately returns the
 * coerced override value; otherwise it falls through to the original method body with an identical
 * stack-map frame ({@link Opcodes#F_SAME}), avoiding {@link ClassWriter#COMPUTE_FRAMES} class
 * resolution.
 */
public final class MethodHookRewriter {

  private static final String REGISTRY = "ee/schimke/composeai/simulator/hook/MethodHookRegistry";
  private static final String DECISION =
      "ee/schimke/composeai/simulator/hook/MethodHookRegistry$HookDecision";
  private static final String BEFORE_CALL_DESC =
      "(Ljava/lang/String;Ljava/lang/Object;[Ljava/lang/Object;)L" + DECISION + ";";

  private MethodHookRewriter() {}

  /** Rewrites {@code classBytes} if any {@link MethodHookRegistry} rules match its methods. */
  public static byte[] rewrite(String internalClassName, byte[] classBytes) {
    List<MethodHookRegistry.HookRule> rules = MethodHookRegistry.rulesForClass(internalClassName);
    if (rules.isEmpty()) return classBytes;
    try {
      ClassReader reader = new ClassReader(classBytes);
      ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
      boolean[] modified = new boolean[1];
      reader.accept(
          new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(
                int access, String name, String descriptor, String signature, String[] exceptions) {
              MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
              if ((access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) return mv;
              if ("<init>".equals(name) || "<clinit>".equals(name)) return mv;
              MethodHookRegistry.HookRule matched = null;
              for (MethodHookRegistry.HookRule r : rules) {
                if (r.matchesMethod(name, descriptor)) {
                  matched = r;
                  break;
                }
              }
              if (matched == null) return mv;
              matched.instrumented = true;
              modified[0] = true;
              boolean isStatic = (access & Opcodes.ACC_STATIC) != 0;
              return new HookMethodVisitor(mv, matched.id, isStatic, descriptor);
            }
          },
          0);
      return modified[0] ? writer.toByteArray() : classBytes;
    } catch (RuntimeException e) {
      System.err.println(
          "android-simulator: failed to instrument hooks on " + internalClassName + ": " + e);
      return classBytes;
    }
  }

  private static final class HookMethodVisitor extends MethodVisitor {
    private final String hookId;
    private final boolean isStatic;
    private final Type[] argTypes;
    private final Type returnType;

    HookMethodVisitor(MethodVisitor mv, String hookId, boolean isStatic, String descriptor) {
      super(Opcodes.ASM9, mv);
      this.hookId = hookId;
      this.isStatic = isStatic;
      this.argTypes = Type.getArgumentTypes(descriptor);
      this.returnType = Type.getReturnType(descriptor);
    }

    @Override
    public void visitCode() {
      super.visitCode();

      // Call MethodHookRegistry.beforeCall(hookId, thisOrNull, argsArray)
      mv.visitLdcInsn(hookId);
      if (isStatic) {
        mv.visitInsn(Opcodes.ACONST_NULL);
      } else {
        mv.visitVarInsn(Opcodes.ALOAD, 0);
      }

      pushInt(argTypes.length);
      mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
      int localSlot = isStatic ? 0 : 1;
      for (int i = 0; i < argTypes.length; i++) {
        mv.visitInsn(Opcodes.DUP);
        pushInt(i);
        boxArg(argTypes[i], localSlot);
        mv.visitInsn(Opcodes.AASTORE);
        localSlot += argTypes[i].getSize();
      }

      mv.visitMethodInsn(
          Opcodes.INVOKESTATIC, REGISTRY, "beforeCall", BEFORE_CALL_DESC, false);

      // Stack: [HookDecision]
      mv.visitInsn(Opcodes.DUP);
      mv.visitFieldInsn(Opcodes.GETFIELD, DECISION, "shouldReturn", "Z");
      Label proceed = new Label();
      mv.visitJumpInsn(Opcodes.IFEQ, proceed);

      // Stack: [HookDecision] -> return coerced value
      mv.visitFieldInsn(Opcodes.GETFIELD, DECISION, "value", "Ljava/lang/Object;");
      emitReturn(returnType);

      // Stack: [HookDecision] -> pop and fall through to original body
      mv.visitLabel(proceed);
      mv.visitFrame(Opcodes.F_SAME1, 0, null, 1, new Object[] {DECISION});
      mv.visitInsn(Opcodes.POP);
    }

    private void pushInt(int value) {
      if (value >= -1 && value <= 5) {
        mv.visitInsn(Opcodes.ICONST_0 + value);
      } else if (value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE) {
        mv.visitIntInsn(Opcodes.BIPUSH, value);
      } else {
        mv.visitLdcInsn(value);
      }
    }

    private void boxArg(Type t, int slot) {
      switch (t.getSort()) {
        case Type.BOOLEAN -> {
          mv.visitVarInsn(Opcodes.ILOAD, slot);
          mv.visitMethodInsn(
              Opcodes.INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false);
        }
        case Type.BYTE -> {
          mv.visitVarInsn(Opcodes.ILOAD, slot);
          mv.visitMethodInsn(
              Opcodes.INVOKESTATIC, "java/lang/Byte", "valueOf", "(B)Ljava/lang/Byte;", false);
        }
        case Type.CHAR -> {
          mv.visitVarInsn(Opcodes.ILOAD, slot);
          mv.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              "java/lang/Character",
              "valueOf",
              "(C)Ljava/lang/Character;",
              false);
        }
        case Type.SHORT -> {
          mv.visitVarInsn(Opcodes.ILOAD, slot);
          mv.visitMethodInsn(
              Opcodes.INVOKESTATIC, "java/lang/Short", "valueOf", "(S)Ljava/lang/Short;", false);
        }
        case Type.INT -> {
          mv.visitVarInsn(Opcodes.ILOAD, slot);
          mv.visitMethodInsn(
              Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
        }
        case Type.LONG -> {
          mv.visitVarInsn(Opcodes.LLOAD, slot);
          mv.visitMethodInsn(
              Opcodes.INVOKESTATIC, "java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", false);
        }
        case Type.FLOAT -> {
          mv.visitVarInsn(Opcodes.FLOAD, slot);
          mv.visitMethodInsn(
              Opcodes.INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", false);
        }
        case Type.DOUBLE -> {
          mv.visitVarInsn(Opcodes.DLOAD, slot);
          mv.visitMethodInsn(
              Opcodes.INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false);
        }
        default -> mv.visitVarInsn(Opcodes.ALOAD, slot);
      }
    }

    private void emitReturn(Type t) {
      switch (t.getSort()) {
        case Type.VOID -> {
          mv.visitInsn(Opcodes.POP);
          mv.visitInsn(Opcodes.RETURN);
        }
        case Type.BOOLEAN -> {
          mv.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              "ee/schimke/composeai/simulator/hook/MethodHookRewriter",
              "toBoolean",
              "(Ljava/lang/Object;)Z",
              false);
          mv.visitInsn(Opcodes.IRETURN);
        }
        case Type.BYTE -> {
          mv.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              "ee/schimke/composeai/simulator/hook/MethodHookRewriter",
              "toInt",
              "(Ljava/lang/Object;)I",
              false);
          mv.visitInsn(Opcodes.I2B);
          mv.visitInsn(Opcodes.IRETURN);
        }
        case Type.CHAR -> {
          mv.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              "ee/schimke/composeai/simulator/hook/MethodHookRewriter",
              "toInt",
              "(Ljava/lang/Object;)I",
              false);
          mv.visitInsn(Opcodes.I2C);
          mv.visitInsn(Opcodes.IRETURN);
        }
        case Type.SHORT -> {
          mv.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              "ee/schimke/composeai/simulator/hook/MethodHookRewriter",
              "toInt",
              "(Ljava/lang/Object;)I",
              false);
          mv.visitInsn(Opcodes.I2S);
          mv.visitInsn(Opcodes.IRETURN);
        }
        case Type.INT -> {
          mv.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              "ee/schimke/composeai/simulator/hook/MethodHookRewriter",
              "toInt",
              "(Ljava/lang/Object;)I",
              false);
          mv.visitInsn(Opcodes.IRETURN);
        }
        case Type.LONG -> {
          mv.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              "ee/schimke/composeai/simulator/hook/MethodHookRewriter",
              "toLong",
              "(Ljava/lang/Object;)J",
              false);
          mv.visitInsn(Opcodes.LRETURN);
        }
        case Type.FLOAT -> {
          mv.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              "ee/schimke/composeai/simulator/hook/MethodHookRewriter",
              "toFloat",
              "(Ljava/lang/Object;)F",
              false);
          mv.visitInsn(Opcodes.FRETURN);
        }
        case Type.DOUBLE -> {
          mv.visitMethodInsn(
              Opcodes.INVOKESTATIC,
              "ee/schimke/composeai/simulator/hook/MethodHookRewriter",
              "toDouble",
              "(Ljava/lang/Object;)D",
              false);
          mv.visitInsn(Opcodes.DRETURN);
        }
        default -> {
          String internal = t.getInternalName();
          if (!"java/lang/Object".equals(internal)) {
            mv.visitTypeInsn(Opcodes.CHECKCAST, internal);
          }
          mv.visitInsn(Opcodes.ARETURN);
        }
      }
    }
  }

  // Runtime coercion helpers called by instrumented bytecode.
  public static boolean toBoolean(Object v) {
    if (v instanceof Boolean b) return b;
    if (v instanceof Number n) return n.doubleValue() != 0.0;
    if (v == null) return false;
    String s = String.valueOf(v).trim();
    return "true".equalsIgnoreCase(s) || "1".equals(s);
  }

  public static int toInt(Object v) {
    if (v instanceof Number n) return n.intValue();
    if (v instanceof Boolean b) return b ? 1 : 0;
    return v == null ? 0 : Integer.parseInt(String.valueOf(v).trim());
  }

  public static long toLong(Object v) {
    if (v instanceof Number n) return n.longValue();
    if (v instanceof Boolean b) return b ? 1L : 0L;
    return v == null ? 0L : Long.parseLong(String.valueOf(v).trim());
  }

  public static float toFloat(Object v) {
    if (v instanceof Number n) return n.floatValue();
    return v == null ? 0f : Float.parseFloat(String.valueOf(v).trim());
  }

  public static double toDouble(Object v) {
    if (v instanceof Number n) return n.doubleValue();
    return v == null ? 0.0 : Double.parseDouble(String.valueOf(v).trim());
  }
}
