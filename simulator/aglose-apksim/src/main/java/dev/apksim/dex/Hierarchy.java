/*
 * Copyright 2026 The apksim authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * Copied from https://github.com/aglose/apksim (runtime/src/main/java/dev/apksim/dex/).
 */
package dev.apksim.dex;

/**
 * What the translator may ask about the classes of the whole app, which one DEX file does not hold: R8 puts a class
 * and its superclass or interfaces in different files (classes4.dex and classes9.dex). {@code null} means the class is
 * not the app's (the framework, a library on the class path).
 */
@FunctionalInterface
public interface Hierarchy {
  /**
   * A class's superclass (null for none), its listed interfaces, and whether it declares the method
   * {@code name + descriptor} itself.
   */
  record Shape(String superclass, String[] interfaces, boolean declares) {}

  Shape of(String internalName, String methodName, String descriptor);

  /** One DEX file's view: what the translator knew before the app's other files were consulted. */
  static Hierarchy of(DexFile dex) {
    return (cls, name, desc) -> {
      int def = dex.classDefIndex(cls);
      if (def < 0) return null;
      return new Shape(dex.superclassOf(def), dex.interfacesOf(def), dex.declaresMethod(def, name, desc));
    };
  }
}
