package ee.schimke.composeai.simulator.healthconnect;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Reflective helpers bridging {@link HealthConnectSim}'s in-memory record store with both Jetpack
 * {@code androidx.health.connect.client.*} types and Android platform {@code
 * android.health.connect.*} types without requiring Jetpack Health Connect on the simulator
 * compile classpath.
 */
final class HealthConnectReflect {

  private static final String JETPACK_PKG = "androidx.health.connect.client";

  private HealthConnectReflect() {}

  /** Strips a trailing {@code kotlin.coroutines.Continuation} argument if present. */
  static Object[] stripContinuation(Object[] args) {
    if (args == null || args.length == 0) return new Object[0];
    Object last = args[args.length - 1];
    if (last != null && isContinuation(last.getClass())) {
      Object[] trimmed = new Object[args.length - 1];
      System.arraycopy(args, 0, trimmed, 0, trimmed.length);
      return trimmed;
    }
    return args;
  }

  private static boolean isContinuation(Class<?> cls) {
    for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
      if ("kotlin.coroutines.Continuation".equals(c.getName())) return true;
      for (Class<?> iface : c.getInterfaces()) {
        if ("kotlin.coroutines.Continuation".equals(iface.getName())) return true;
      }
    }
    return false;
  }

  /** Returns {@code kotlin.Unit.INSTANCE} if available on {@code loader}, else {@code null}. */
  static Object kotlinUnit(ClassLoader loader) {
    try {
      Class<?> unitCls = Class.forName("kotlin.Unit", false, loader);
      Field inst = unitCls.getField("INSTANCE");
      return inst.get(null);
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  /** Extracts the simple record type name from a {@code Class<?>}, {@code KClass<?>}, or string. */
  static String extractRecordTypeName(Object typeObj) {
    if (typeObj == null) return "";
    if (typeObj instanceof String) {
      return HealthConnectSim.canonicalRecordType((String) typeObj);
    }
    if (typeObj instanceof Class<?>) {
      return HealthConnectSim.canonicalRecordType(((Class<?>) typeObj).getSimpleName());
    }
    // Kotlin KClass: try getJClass() (ClassBasedDeclarationContainer) or getSimpleName()
    Object jClass = invokeNoArg(typeObj, "getJClass");
    if (jClass instanceof Class<?>) {
      return HealthConnectSim.canonicalRecordType(((Class<?>) jClass).getSimpleName());
    }
    Object simple = invokeNoArg(typeObj, "getSimpleName");
    if (simple instanceof String) {
      return HealthConnectSim.canonicalRecordType((String) simple);
    }
    Object qualified = invokeNoArg(typeObj, "getQualifiedName");
    if (qualified instanceof String) {
      String q = (String) qualified;
      int dot = q.lastIndexOf('.');
      return HealthConnectSim.canonicalRecordType(dot >= 0 ? q.substring(dot + 1) : q);
    }
    return HealthConnectSim.canonicalRecordType(typeObj.toString());
  }

  /** Extracts {@code [startInstant, endInstant]} from a Jetpack or platform TimeRangeFilter. */
  static Instant[] extractTimeRange(Object filter) {
    if (filter == null) return new Instant[] {null, null};
    Instant start = asInstant(invokeNoArg(filter, "getStartTime"));
    Instant end = asInstant(invokeNoArg(filter, "getEndTime"));
    if (start == null) {
      start = asInstant(invokeNoArg(filter, "getLocalStartTime"));
    }
    if (end == null) {
      end = asInstant(invokeNoArg(filter, "getLocalEndTime"));
    }
    return new Instant[] {start, end};
  }

  private static Instant asInstant(Object value) {
    if (value instanceof Instant) return (Instant) value;
    if (value instanceof LocalDateTime) {
      return ((LocalDateTime) value).toInstant(ZoneOffset.UTC);
    }
    return null;
  }

  /** Extracts metadata fields and values from a Jetpack or platform record object. */
  static HealthConnectSim.StoredRecord extractStoredRecord(
      Object record, String assignedId, boolean isPlatform) {
    String recordType = HealthConnectSim.canonicalRecordType(record.getClass().getSimpleName());
    Object metadata = invokeNoArg(record, "getMetadata");
    String id = stringOrNull(invokeNoArg(metadata, "getId"));
    if (id == null || id.isEmpty()) {
      id = assignedId;
    }
    String clientRecordId = stringOrNull(invokeNoArg(metadata, "getClientRecordId"));
    Object dataOriginObj = invokeNoArg(metadata, "getDataOrigin");
    String dataOrigin = stringOrNull(invokeNoArg(dataOriginObj, "getPackageName"));
    if (dataOrigin == null || dataOrigin.isEmpty()) {
      dataOrigin = HealthConnectSim.DEFAULT_DATA_ORIGIN;
    }

    Instant start = asInstant(invokeNoArg(record, "getStartTime"));
    Instant end = asInstant(invokeNoArg(record, "getEndTime"));
    Instant time = asInstant(invokeNoArg(record, "getTime"));
    if (start == null && time != null) {
      start = time;
      end = time;
    }
    if (start == null) start = Instant.now();
    if (end == null) end = start;

    double numericValue = 0.0;
    List<HealthConnectSim.HeartRateSampleData> samples = new ArrayList<>();
    String title = stringOrNull(invokeNoArg(record, "getTitle"));
    String notes = stringOrNull(invokeNoArg(record, "getNotes"));
    int exerciseType = 0;

    switch (recordType) {
      case HealthConnectSim.TYPE_STEPS:
        {
          Object count = invokeNoArg(record, "getCount");
          if (count instanceof Number) numericValue = ((Number) count).doubleValue();
          break;
        }
      case HealthConnectSim.TYPE_HEART_RATE:
        {
          Object samplesObj = invokeNoArg(record, "getSamples");
          if (samplesObj instanceof Collection<?>) {
            double sum = 0.0;
            int n = 0;
            for (Object s : (Collection<?>) samplesObj) {
              Instant sampleTime = asInstant(invokeNoArg(s, "getTime"));
              Object bpmObj = invokeNoArg(s, "getBeatsPerMinute");
              long bpm = bpmObj instanceof Number ? ((Number) bpmObj).longValue() : 0L;
              samples.add(
                  new HealthConnectSim.HeartRateSampleData(
                      sampleTime != null ? sampleTime : start, bpm));
              sum += bpm;
              n++;
            }
            if (n > 0) numericValue = sum / n;
          }
          break;
        }
      case HealthConnectSim.TYPE_WEIGHT:
        {
          Object mass = invokeNoArg(record, "getWeight");
          Object kg = invokeNoArg(mass, "getInKilograms");
          if (kg instanceof Number) {
            numericValue = ((Number) kg).doubleValue();
          } else {
            Object grams = invokeNoArg(mass, "getInGrams");
            if (grams instanceof Number) {
              numericValue = ((Number) grams).doubleValue() / 1000.0;
            }
          }
          break;
        }
      case HealthConnectSim.TYPE_ACTIVE_CALORIES:
        {
          Object energy = invokeNoArg(record, "getEnergy");
          Object kcal = invokeNoArg(energy, "getInKilocalories");
          if (kcal instanceof Number) {
            numericValue = ((Number) kcal).doubleValue();
          } else {
            Object cal = invokeNoArg(energy, "getInCalories");
            if (cal instanceof Number) {
              numericValue = ((Number) cal).doubleValue() / 1000.0;
            }
          }
          break;
        }
      case HealthConnectSim.TYPE_DISTANCE:
        {
          Object dist = invokeNoArg(record, "getDistance");
          Object meters = invokeNoArg(dist, "getInMeters");
          if (meters instanceof Number) {
            numericValue = ((Number) meters).doubleValue();
          }
          break;
        }
      case HealthConnectSim.TYPE_EXERCISE:
        {
          Object exType = invokeNoArg(record, "getExerciseType");
          if (exType instanceof Number) {
            exerciseType = ((Number) exType).intValue();
            numericValue = exerciseType;
          }
          break;
        }
      case HealthConnectSim.TYPE_SLEEP:
        {
          numericValue = Math.max(0L, end.toEpochMilli() - start.toEpochMilli());
          break;
        }
      default:
        break;
    }

    HealthConnectSim.StoredRecord stored =
        new HealthConnectSim.StoredRecord(
            id,
            clientRecordId,
            recordType,
            start,
            end,
            numericValue,
            samples,
            title,
            notes,
            exerciseType,
            dataOrigin,
            Instant.now());
    if (isPlatform) {
      stored.rawPlatformRecord = record;
    } else {
      stored.rawJetpackRecord = record;
    }
    return stored;
  }

  private static final String PLATFORM_PKG = "android.health.connect.datatypes";

  /** Returns true when {@code record}'s metadata ID already matches {@code expectedUid}. */
  static boolean hasMatchingMetadataId(Object record, String expectedUid) {
    if (record == null || expectedUid == null || expectedUid.isEmpty()) return false;
    Object metadata = invokeNoArg(record, "getMetadata");
    String id = stringOrNull(invokeNoArg(metadata, "getId"));
    return expectedUid.equals(id);
  }

  /** Converts a {@link HealthConnectSim.StoredRecord} into a Jetpack record instance. */
  static Object toJetpackRecord(HealthConnectSim.StoredRecord r, ClassLoader loader) {
    if (r.rawJetpackRecord != null && hasMatchingMetadataId(r.rawJetpackRecord, r.uid)) {
      return r.rawJetpackRecord;
    }
    Object reconstructed = reconstructJetpackRecord(r, loader);
    if (reconstructed != null) {
      return reconstructed;
    }
    if (r.rawJetpackRecord != null) {
      Object metadata = createJetpackMetadata(r, loader);
      Object copied = copyRecordWithMetadata(r.rawJetpackRecord, metadata);
      return copied != null ? copied : r.rawJetpackRecord;
    }
    return null;
  }

  private static Object reconstructJetpackRecord(
      HealthConnectSim.StoredRecord r, ClassLoader loader) {
    String className = JETPACK_PKG + ".records." + r.recordType;
    try {
      Class<?> cls = Class.forName(className, false, loader);
      Object metadata = createJetpackMetadata(r, loader);
      switch (r.recordType) {
        case HealthConnectSim.TYPE_STEPS:
          return instantiateByArgs(
              cls,
              new Object[] {
                r.startTime, ZoneOffset.UTC, r.endTime, ZoneOffset.UTC, (long) r.numericValue, metadata
              },
              new Object[] {
                r.startTime, ZoneOffset.UTC, r.endTime, ZoneOffset.UTC, (long) r.numericValue
              });
        case HealthConnectSim.TYPE_HEART_RATE:
          {
            List<Object> samples = new ArrayList<>();
            Class<?> sampleCls = Class.forName(className + "$Sample", false, loader);
            if (r.heartRateSamples.isEmpty()) {
              Object sample =
                  instantiateByArgs(
                      sampleCls, new Object[] {r.startTime, Math.round(r.numericValue)});
              if (sample != null) samples.add(sample);
            } else {
              for (HealthConnectSim.HeartRateSampleData s : r.heartRateSamples) {
                Object sample = instantiateByArgs(sampleCls, new Object[] {s.time, s.bpm});
                if (sample != null) samples.add(sample);
              }
            }
            return instantiateByArgs(
                cls,
                new Object[] {r.startTime, ZoneOffset.UTC, r.endTime, ZoneOffset.UTC, samples, metadata},
                new Object[] {r.startTime, ZoneOffset.UTC, r.endTime, ZoneOffset.UTC, samples});
          }
        case HealthConnectSim.TYPE_WEIGHT:
          {
            Object mass = createUnit(JETPACK_PKG + ".units.Mass", "kilograms", r.numericValue, loader);
            return instantiateByArgs(
                cls,
                new Object[] {r.startTime, ZoneOffset.UTC, mass, metadata},
                new Object[] {r.startTime, ZoneOffset.UTC, mass});
          }
        case HealthConnectSim.TYPE_ACTIVE_CALORIES:
          {
            Object energy =
                createUnit(JETPACK_PKG + ".units.Energy", "kilocalories", r.numericValue, loader);
            return instantiateByArgs(
                cls,
                new Object[] {r.startTime, ZoneOffset.UTC, r.endTime, ZoneOffset.UTC, energy, metadata},
                new Object[] {r.startTime, ZoneOffset.UTC, r.endTime, ZoneOffset.UTC, energy});
          }
        case HealthConnectSim.TYPE_DISTANCE:
          {
            Object length =
                createUnit(JETPACK_PKG + ".units.Length", "meters", r.numericValue, loader);
            return instantiateByArgs(
                cls,
                new Object[] {r.startTime, ZoneOffset.UTC, r.endTime, ZoneOffset.UTC, length, metadata},
                new Object[] {r.startTime, ZoneOffset.UTC, r.endTime, ZoneOffset.UTC, length});
          }
        case HealthConnectSim.TYPE_SLEEP:
          return instantiateByArgs(
              cls,
              new Object[] {
                r.startTime,
                ZoneOffset.UTC,
                r.endTime,
                ZoneOffset.UTC,
                r.title,
                r.notes,
                Collections.emptyList(),
                metadata
              },
              new Object[] {
                r.startTime,
                ZoneOffset.UTC,
                r.endTime,
                ZoneOffset.UTC,
                r.title,
                r.notes,
                Collections.emptyList()
              },
              new Object[] {
                r.startTime, ZoneOffset.UTC, r.endTime, ZoneOffset.UTC, r.title, r.notes, metadata
              });
        case HealthConnectSim.TYPE_EXERCISE:
          return instantiateByArgs(
              cls,
              new Object[] {
                r.startTime,
                ZoneOffset.UTC,
                r.endTime,
                ZoneOffset.UTC,
                r.exerciseType,
                r.title,
                r.notes,
                Collections.emptyList(),
                Collections.emptyList(),
                null,
                metadata
              },
              new Object[] {
                r.startTime,
                ZoneOffset.UTC,
                r.endTime,
                ZoneOffset.UTC,
                r.exerciseType,
                r.title,
                r.notes,
                metadata
              },
              new Object[] {
                r.startTime, ZoneOffset.UTC, r.endTime, ZoneOffset.UTC, r.exerciseType, metadata
              });
        default:
          return null;
      }
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  private static Object copyRecordWithMetadata(Object rawRecord, Object newMetadata) {
    if (rawRecord == null || newMetadata == null) return rawRecord;
    Class<?> cls = rawRecord.getClass();
    List<Object> fieldValues = new ArrayList<>();
    boolean replaced = false;
    for (Field f : cls.getDeclaredFields()) {
      if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
      try {
        f.setAccessible(true);
        Object val = f.get(rawRecord);
        if (!replaced
            && (f.getType().isAssignableFrom(newMetadata.getClass())
                || "metadata".equals(f.getName()))) {
          fieldValues.add(newMetadata);
          replaced = true;
        } else {
          fieldValues.add(val);
        }
      } catch (ReflectiveOperationException ignored) {
        return rawRecord;
      }
    }
    if (replaced) {
      Object copied = instantiateByArgs(cls, fieldValues.toArray());
      if (copied != null) return copied;
    }
    return rawRecord;
  }

  /**
   * Converts a {@link HealthConnectSim.StoredRecord} into an Android platform {@code
   * android.health.connect.datatypes.Record} instance.
   */
  static Object toPlatformRecord(HealthConnectSim.StoredRecord r, ClassLoader loader) {
    if (r.rawPlatformRecord != null && hasMatchingMetadataId(r.rawPlatformRecord, r.uid)) {
      return r.rawPlatformRecord;
    }
    Object metadata = createPlatformMetadata(r, loader);
    if (metadata == null) {
      return r.rawPlatformRecord;
    }
    try {
      switch (r.recordType) {
        case HealthConnectSim.TYPE_STEPS:
          {
            Class<?> builderCls =
                Class.forName(PLATFORM_PKG + ".StepsRecord$Builder", false, loader);
            Object builder =
                instantiateByArgs(
                    builderCls,
                    new Object[] {metadata, r.startTime, r.endTime, Math.round(r.numericValue)});
            return invokeNoArg(builder, "build");
          }
        case HealthConnectSim.TYPE_HEART_RATE:
          {
            Class<?> sampleCls =
                Class.forName(PLATFORM_PKG + ".HeartRateRecord$HeartRateSample", false, loader);
            List<Object> samples = new ArrayList<>();
            if (r.heartRateSamples.isEmpty()) {
              Object sample =
                  instantiateByArgs(
                      sampleCls, new Object[] {Math.round(r.numericValue), r.startTime});
              if (sample != null) samples.add(sample);
            } else {
              for (HealthConnectSim.HeartRateSampleData s : r.heartRateSamples) {
                Object sample = instantiateByArgs(sampleCls, new Object[] {s.bpm, s.time});
                if (sample != null) samples.add(sample);
              }
            }
            Class<?> builderCls =
                Class.forName(PLATFORM_PKG + ".HeartRateRecord$Builder", false, loader);
            Object builder =
                instantiateByArgs(
                    builderCls, new Object[] {metadata, r.startTime, r.endTime, samples});
            return invokeNoArg(builder, "build");
          }
        case HealthConnectSim.TYPE_WEIGHT:
          {
            Object mass =
                createUnit(
                    PLATFORM_PKG + ".units.Mass", "fromGrams", r.numericValue * 1000.0, loader);
            Class<?> builderCls =
                Class.forName(PLATFORM_PKG + ".WeightRecord$Builder", false, loader);
            Object builder =
                instantiateByArgs(builderCls, new Object[] {metadata, r.startTime, mass});
            return invokeNoArg(builder, "build");
          }
        case HealthConnectSim.TYPE_ACTIVE_CALORIES:
          {
            Object energy =
                createUnit(
                    PLATFORM_PKG + ".units.Energy",
                    "fromCalories",
                    r.numericValue * 1000.0,
                    loader);
            Class<?> builderCls =
                Class.forName(PLATFORM_PKG + ".ActiveCaloriesBurnedRecord$Builder", false, loader);
            Object builder =
                instantiateByArgs(
                    builderCls, new Object[] {metadata, r.startTime, r.endTime, energy});
            return invokeNoArg(builder, "build");
          }
        case HealthConnectSim.TYPE_DISTANCE:
          {
            Object length =
                createUnit(PLATFORM_PKG + ".units.Length", "fromMeters", r.numericValue, loader);
            Class<?> builderCls =
                Class.forName(PLATFORM_PKG + ".DistanceRecord$Builder", false, loader);
            Object builder =
                instantiateByArgs(
                    builderCls, new Object[] {metadata, r.startTime, r.endTime, length});
            return invokeNoArg(builder, "build");
          }
        case HealthConnectSim.TYPE_SLEEP:
          {
            Class<?> builderCls =
                Class.forName(PLATFORM_PKG + ".SleepSessionRecord$Builder", false, loader);
            Object builder =
                instantiateByArgs(builderCls, new Object[] {metadata, r.startTime, r.endTime});
            if (r.title != null) {
              invokeMethod(builder, "setTitle", new Class<?>[] {CharSequence.class}, r.title);
            }
            if (r.notes != null) {
              invokeMethod(builder, "setNotes", new Class<?>[] {CharSequence.class}, r.notes);
            }
            return invokeNoArg(builder, "build");
          }
        case HealthConnectSim.TYPE_EXERCISE:
          {
            Class<?> builderCls =
                Class.forName(PLATFORM_PKG + ".ExerciseSessionRecord$Builder", false, loader);
            Object builder =
                instantiateByArgs(
                    builderCls, new Object[] {metadata, r.startTime, r.endTime, r.exerciseType});
            if (r.title != null) {
              invokeMethod(builder, "setTitle", new Class<?>[] {CharSequence.class}, r.title);
            }
            if (r.notes != null) {
              invokeMethod(builder, "setNotes", new Class<?>[] {CharSequence.class}, r.notes);
            }
            return invokeNoArg(builder, "build");
          }
        default:
          return r.rawPlatformRecord;
      }
    } catch (ClassNotFoundException | RuntimeException e) {
      return r.rawPlatformRecord;
    }
  }

  private static Object createPlatformMetadata(
      HealthConnectSim.StoredRecord r, ClassLoader loader) {
    try {
      Object dataOrigin = null;
      if (r.dataOriginPackage != null && !r.dataOriginPackage.isEmpty()) {
        Class<?> originBuilderCls =
            Class.forName(PLATFORM_PKG + ".DataOrigin$Builder", false, loader);
        Object originBuilder = instantiateByArgs(originBuilderCls, new Object[0]);
        if (originBuilder != null) {
          invokeMethod(
              originBuilder,
              "setPackageName",
              new Class<?>[] {String.class},
              r.dataOriginPackage);
          dataOrigin = invokeNoArg(originBuilder, "build");
        }
      }
      Class<?> metaBuilderCls = Class.forName(PLATFORM_PKG + ".Metadata$Builder", false, loader);
      Object metaBuilder = instantiateByArgs(metaBuilderCls, new Object[0]);
      if (metaBuilder == null) return null;
      if (r.uid != null && !r.uid.isEmpty()) {
        invokeMethod(metaBuilder, "setId", new Class<?>[] {String.class}, r.uid);
      }
      if (r.clientRecordId != null && !r.clientRecordId.isEmpty()) {
        invokeMethod(
            metaBuilder, "setClientRecordId", new Class<?>[] {String.class}, r.clientRecordId);
      }
      if (dataOrigin != null) {
        Class<?> originCls = Class.forName(PLATFORM_PKG + ".DataOrigin", false, loader);
        invokeMethod(metaBuilder, "setDataOrigin", new Class<?>[] {originCls}, dataOrigin);
      }
      if (r.lastModifiedTime != null) {
        invokeMethod(
            metaBuilder,
            "setLastModifiedTime",
            new Class<?>[] {Instant.class},
            r.lastModifiedTime);
      }
      return invokeNoArg(metaBuilder, "build");
    } catch (ClassNotFoundException | RuntimeException e) {
      return null;
    }
  }

  private static Object createUnit(
      String className, String factoryMethod, double value, ClassLoader loader) {
    try {
      Class<?> cls = Class.forName(className, false, loader);
      try {
        Method m = cls.getMethod(factoryMethod, double.class);
        m.setAccessible(true);
        return m.invoke(null, value);
      } catch (NoSuchMethodException ignored) {
      }
      // Try Kotlin Companion factory
      try {
        Field compField = cls.getField("Companion");
        Object comp = compField.get(null);
        if (comp != null) {
          Method m = comp.getClass().getMethod(factoryMethod, double.class);
          m.setAccessible(true);
          return m.invoke(comp, value);
        }
      } catch (ReflectiveOperationException ignored) {
      }
      return instantiateByArgs(cls, new Object[] {value});
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  private static Object createJetpackMetadata(HealthConnectSim.StoredRecord r, ClassLoader loader) {
    try {
      Class<?> metaCls = Class.forName(JETPACK_PKG + ".metadata.Metadata", false, loader);
      Object dataOrigin = createJetpackDataOrigin(r.dataOriginPackage, loader);
      Object created =
          instantiateByArgs(
              metaCls,
              new Object[] {
                r.uid, dataOrigin, r.lastModifiedTime, r.clientRecordId, 0L, null, 0
              },
              new Object[] {r.uid, dataOrigin, r.lastModifiedTime, r.clientRecordId, 0L, null},
              new Object[] {r.uid, r.clientRecordId, dataOrigin},
              new Object[] {r.uid},
              new Object[0]);
      if (created != null) return created;
      try {
        Field empty = metaCls.getField("EMPTY");
        return empty.get(null);
      } catch (ReflectiveOperationException ignored) {
      }
    } catch (ClassNotFoundException ignored) {
    }
    return null;
  }

  private static Object createJetpackDataOrigin(String packageName, ClassLoader loader) {
    try {
      Class<?> cls = Class.forName(JETPACK_PKG + ".metadata.DataOrigin", false, loader);
      return instantiateByArgs(cls, new Object[] {packageName});
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  /** Builds a Jetpack {@code InsertRecordsResponse}. */
  static Object buildJetpackInsertResponse(List<String> ids, ClassLoader loader) {
    try {
      Class<?> cls =
          Class.forName(JETPACK_PKG + ".response.InsertRecordsResponse", false, loader);
      return instantiateByArgs(cls, new Object[] {ids});
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  /** Builds a Jetpack {@code ReadRecordResponse}. */
  static Object buildJetpackReadRecordResponse(Object record, ClassLoader loader) {
    try {
      Class<?> cls =
          Class.forName(JETPACK_PKG + ".response.ReadRecordResponse", false, loader);
      return instantiateByArgs(cls, new Object[] {record});
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  /** Builds a Jetpack {@code ReadRecordsResponse}. */
  static Object buildJetpackReadRecordsResponse(
      List<Object> records, String pageToken, ClassLoader loader) {
    try {
      Class<?> cls =
          Class.forName(JETPACK_PKG + ".response.ReadRecordsResponse", false, loader);
      return instantiateByArgs(cls, new Object[] {records, pageToken});
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  /** Builds a Jetpack {@code AggregationResult}. */
  static Object buildJetpackAggregationResult(
      Map<String, Long> longValues,
      Map<String, Double> doubleValues,
      Set<String> dataOriginPackages,
      ClassLoader loader) {
    try {
      Class<?> cls =
          Class.forName(JETPACK_PKG + ".aggregate.AggregationResult", false, loader);
      Set<Object> origins = new LinkedHashSet<>();
      for (String pkg : dataOriginPackages) {
        Object origin = createJetpackDataOrigin(pkg, loader);
        if (origin != null) origins.add(origin);
      }
      return instantiateByArgs(
          cls,
          new Object[] {longValues, doubleValues, origins},
          new Object[] {longValues, doubleValues});
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  /** Builds a Jetpack {@code ChangesResponse}. */
  static Object buildJetpackChangesResponse(
      String nextToken,
      boolean hasMore,
      boolean tokenExpired,
      List<HealthConnectSim.ChangeEntry> entries,
      ClassLoader loader) {
    try {
      Class<?> respCls =
          Class.forName(JETPACK_PKG + ".response.ChangesResponse", false, loader);
      Class<?> upsertCls =
          Class.forName(JETPACK_PKG + ".changes.UpsertionChange", false, loader);
      Class<?> deleteCls =
          Class.forName(JETPACK_PKG + ".changes.DeletionChange", false, loader);
      List<Object> changes = new ArrayList<>();
      for (HealthConnectSim.ChangeEntry entry : entries) {
        if (entry.deletion) {
          Object del = instantiateByArgs(deleteCls, new Object[] {entry.recordId});
          if (del != null) changes.add(del);
        } else if (entry.record != null) {
          Object rec = toJetpackRecord(entry.record, loader);
          if (rec != null) {
            Object up = instantiateByArgs(upsertCls, new Object[] {rec});
            if (up != null) changes.add(up);
          }
        }
      }
      return instantiateByArgs(
          respCls,
          new Object[] {nextToken, hasMore, tokenExpired, changes},
          new Object[] {changes, nextToken, hasMore, tokenExpired});
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  /** Extracts the metric key string from a Jetpack {@code AggregateMetric}. */
  static String extractMetricKey(Object metric) {
    if (metric == null) return "";
    for (String methodName : new String[] {"getMetricKey", "getMetricKey$connect_client_release"}) {
      Object res = invokeNoArg(metric, methodName);
      if (res instanceof String && !((String) res).isEmpty()) {
        return (String) res;
      }
    }
    Object fieldVal = readField(metric, "metricKey");
    if (fieldVal instanceof String && !((String) fieldVal).isEmpty()) {
      return (String) fieldVal;
    }
    String dataType = stringOrNull(readField(metric, "dataTypeName"));
    Object aggType = readField(metric, "aggregationType");
    String aggStr = stringOrNull(readField(aggType, "aggregationString"));
    if (aggStr == null && aggType != null) aggStr = aggType.toString();
    String fieldName = stringOrNull(readField(metric, "fieldName"));
    if (dataType != null) {
      StringBuilder sb = new StringBuilder(dataType);
      if (aggStr != null && !aggStr.isEmpty()) sb.append("_").append(aggStr);
      if (fieldName != null && !fieldName.isEmpty()) sb.append("_").append(fieldName);
      return sb.toString();
    }
    return metric.toString();
  }

  /** Classifies a Jetpack {@code AggregateMetric} into a canonical metric descriptor. */
  static String classifyJetpackMetric(Object metric) {
    String key = extractMetricKey(metric).toLowerCase(Locale.ROOT);
    if (key.contains("steps") || key.contains("count_total")) return "steps_total";
    if (key.contains("heartrate") || key.contains("bpm") || key.contains("heart_rate")) {
      if (key.contains("min")) return "bpm_min";
      if (key.contains("max")) return "bpm_max";
      if (key.contains("count") || key.contains("measurement")) return "bpm_count";
      return "bpm_avg";
    }
    if (key.contains("sleep")) return "sleep_duration_total";
    if (key.contains("weight")) {
      if (key.contains("min")) return "weight_min";
      if (key.contains("max")) return "weight_max";
      return "weight_avg";
    }
    if (key.contains("activecalories") || key.contains("calories") || key.contains("energy")) {
      return "active_calories_total";
    }
    if (key.contains("distance")) return "distance_total";
    if (key.contains("exercise")) return "exercise_duration_total";
    return key;
  }

  /** Builds a platform {@code android.health.connect.InsertRecordsResponse} reflectively. */
  static Object buildPlatformInsertResponse(List<?> records, ClassLoader loader) {
    try {
      Class<?> cls = Class.forName("android.health.connect.InsertRecordsResponse", false, loader);
      return instantiateByArgs(cls, new Object[] {records});
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  /** Builds a platform {@code android.health.connect.ReadRecordsResponse} reflectively. */
  static Object buildPlatformReadResponse(List<?> records, long nextPageToken, ClassLoader loader) {
    try {
      Class<?> cls = Class.forName("android.health.connect.ReadRecordsResponse", false, loader);
      return instantiateByArgs(cls, new Object[] {records, nextPageToken});
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  /** Builds a platform {@code android.health.connect.HealthConnectException} reflectively. */
  static RuntimeException buildPlatformException(int errorCode, String message, ClassLoader loader) {
    try {
      Class<?> cls = Class.forName("android.health.connect.HealthConnectException", false, loader);
      Object ex =
          instantiateByArgs(
              cls, new Object[] {errorCode, message}, new Object[] {errorCode}, new Object[0]);
      if (ex instanceof RuntimeException) return (RuntimeException) ex;
    } catch (ClassNotFoundException ignored) {
    }
    return new SecurityException(message);
  }

  /** Builds a platform {@code android.health.connect.AggregateRecordsResponse} reflectively. */
  static Object buildPlatformAggregateResponse(Map<Object, Object> valuesByType, ClassLoader loader) {
    try {
      Class<?> cls =
          Class.forName("android.health.connect.AggregateRecordsResponse", false, loader);
      // Direct map constructor (for test mirrors or compatible runtimes)
      Object direct = instantiateByArgs(cls, new Object[] {valuesByType});
      if (direct != null) return direct;
      // AOSP internal constructor takes Map<Integer, AggregateResult<?>>
      Map<Integer, Object> byId = new HashMap<>();
      for (Map.Entry<Object, Object> entry : valuesByType.entrySet()) {
        Object idObj = invokeNoArg(entry.getKey(), "getAggregationTypeIdentifier");
        if (idObj instanceof Integer) {
          byId.put((Integer) idObj, entry.getValue());
        }
      }
      return instantiateByArgs(cls, new Object[] {byId});
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  /** Safely invokes a zero-arg method on {@code target}, returning {@code null} on failure. */
  static Object invokeNoArg(Object target, String methodName) {
    if (target == null) return null;
    try {
      Method m = target.getClass().getMethod(methodName);
      m.setAccessible(true);
      return m.invoke(target);
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  /** Safely invokes a method with explicit parameter types on {@code target}. */
  static Object invokeMethod(
      Object target, String methodName, Class<?>[] paramTypes, Object... args) {
    if (target == null) return null;
    try {
      Method m = target.getClass().getMethod(methodName, paramTypes);
      m.setAccessible(true);
      return m.invoke(target, args);
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  static Object readField(Object target, String fieldName) {
    if (target == null) return null;
    for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
      try {
        Field f = c.getDeclaredField(fieldName);
        f.setAccessible(true);
        return f.get(target);
      } catch (ReflectiveOperationException ignored) {
      }
    }
    return null;
  }

  static String stringOrNull(Object value) {
    return value == null ? null : value.toString();
  }

  /** Tries each candidate argument list against all declared constructors of {@code cls}. */
  static Object instantiateByArgs(Class<?> cls, Object[]... candidates) {
    Constructor<?>[] ctors = cls.getDeclaredConstructors();
    for (Object[] args : candidates) {
      for (Constructor<?> ctor : ctors) {
        Class<?>[] paramTypes = ctor.getParameterTypes();
        if (paramTypes.length != args.length) continue;
        if (argsMatch(paramTypes, args)) {
          try {
            ctor.setAccessible(true);
            return ctor.newInstance(args);
          } catch (ReflectiveOperationException ignored) {
          }
        }
      }
    }
    return null;
  }

  private static boolean argsMatch(Class<?>[] paramTypes, Object[] args) {
    for (int i = 0; i < paramTypes.length; i++) {
      Class<?> pt = paramTypes[i];
      Object arg = args[i];
      if (arg == null) {
        if (pt.isPrimitive()) return false;
        continue;
      }
      if (pt.isPrimitive()) {
        if (pt == int.class && arg instanceof Integer) continue;
        if (pt == long.class && arg instanceof Long) continue;
        if (pt == double.class && arg instanceof Double) continue;
        if (pt == float.class && arg instanceof Float) continue;
        if (pt == boolean.class && arg instanceof Boolean) continue;
        return false;
      }
      if (!pt.isAssignableFrom(arg.getClass())) return false;
    }
    return true;
  }
}
