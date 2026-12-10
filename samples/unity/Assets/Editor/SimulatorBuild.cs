using System;
using System.IO;
using UnityEditor;
using UnityEditor.Build;
using UnityEditor.Build.Reporting;
using UnityEditor.SceneManagement;
using UnityEngine;
using UnityEngine.Rendering;

// The build `.github/workflows/unity-sample.yml` runs (game-ci's `buildMethod`): an APK whose
// player the simulator can run on Linux x86_64 (docs/design/SIMULATOR_UNITY.md, "Building a Unity
// app for the simulator"). Arguments, from game-ci or the command line:
//   -customBuildPath <apk>            where the APK goes (game-ci passes it)
//   -sampleEntry GameActivity|Activity  the player's Java entry point (Unity 6's default is GameActivity)
public static class SimulatorBuild
{
    const string ScenePath = "Assets/Scenes/Main.unity";

    public static void Build()
    {
        var output = Argument("-customBuildPath") ?? "Build/Android/unity-sample.apk";
        var entry = Argument("-sampleEntry") ?? "GameActivity";

        // An empty scene: UnitySample makes its cameras when the scene has loaded.
        Directory.CreateDirectory(Path.GetDirectoryName(ScenePath));
        var scene = EditorSceneManager.NewScene(NewSceneSetup.EmptyScene, NewSceneMode.Single);
        EditorSceneManager.SaveScene(scene, ScenePath);

        var android = NamedBuildTarget.Android;
        PlayerSettings.companyName = "android-simulator";
        PlayerSettings.productName = "Unity Sample";
        PlayerSettings.SetApplicationIdentifier(android, "ee.schimke.composeai.simulator.unitysample");
        // x86-64 needs IL2CPP. ARM64 too, so the same APK runs on a phone.
        PlayerSettings.SetScriptingBackend(android, ScriptingImplementation.IL2CPP);
        PlayerSettings.Android.targetArchitectures = AndroidArchitecture.ARM64 | AndroidArchitecture.X86_64;
        // The simulator has OpenGL ES and no Vulkan.
        PlayerSettings.SetUseDefaultGraphicsAPIs(BuildTarget.Android, false);
        PlayerSettings.SetGraphicsAPIs(BuildTarget.Android, new[] { GraphicsDeviceType.OpenGLES3 });
        // One logcat line a Debug.Log, not a stack trace under each.
        PlayerSettings.SetStackTraceLogType(LogType.Log, StackTraceLogType.None);
#if UNITY_2023_1_OR_NEWER
        PlayerSettings.Android.applicationEntry =
            entry == "Activity" ? AndroidApplicationEntry.Activity : AndroidApplicationEntry.GameActivity;
#endif
        EditorUserBuildSettings.buildAppBundle = false;

        Directory.CreateDirectory(Path.GetDirectoryName(Path.GetFullPath(output)));
        var report = BuildPipeline.BuildPlayer(new BuildPlayerOptions
        {
            scenes = new[] { ScenePath },
            locationPathName = output,
            target = BuildTarget.Android,
            options = BuildOptions.None,
        });
        var summary = report.summary;
        Debug.Log($"SimulatorBuild: {summary.result}, {entry}, {summary.totalSize} bytes at {output}");
        if (summary.result != BuildResult.Succeeded)
        {
            EditorApplication.Exit(1);
        }
    }

    static string Argument(string name)
    {
        var args = Environment.GetCommandLineArgs();
        var at = Array.IndexOf(args, name);
        return at >= 0 && at + 1 < args.Length ? args[at + 1] : null;
    }
}
