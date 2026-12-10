using UnityEngine;

// samples/unity's whole game, made in code, so the project carries no scene or asset of its own.
// Two cameras' clears are the picture (a red square on green), so no shader has to survive the
// build's stripping. A tap turns the green blue. Its log lines are what simulator_smoke.py's
// `--check unity` waits for, as samples/native-gl's are for `--check native-gl`.
public sealed class UnitySample : MonoBehaviour
{
    const string Tag = "UnitySample: ";
    const int PassFrames = 60;

    Camera background;
    int frames;
    bool touched;

    [RuntimeInitializeOnLoadMethod(RuntimeInitializeLoadType.AfterSceneLoad)]
    static void Launch()
    {
        new GameObject("UnitySample").AddComponent<UnitySample>();
    }

    void Awake()
    {
        Application.targetFrameRate = 60;
        background = MakeCamera("Background", Color.green, new Rect(0f, 0f, 1f, 1f), 0);
        MakeCamera("Square", Color.red, new Rect(0.25f, 0.25f, 0.5f, 0.5f), 1);
        Debug.Log(Tag + "renderer " + SystemInfo.graphicsDeviceType + ", " +
                  SystemInfo.graphicsDeviceVersion + ", " + SystemInfo.graphicsDeviceName);
    }

    static Camera MakeCamera(string name, Color color, Rect rect, int depth)
    {
        var camera = new GameObject(name).AddComponent<Camera>();
        camera.clearFlags = CameraClearFlags.SolidColor;
        camera.backgroundColor = color;
        camera.rect = rect;
        camera.depth = depth;
        camera.cullingMask = 0;
        return camera;
    }

    void Update()
    {
        frames++;
        if (frames == PassFrames)
        {
            Debug.Log(Tag + "PASS " + PassFrames + " frames (" + Screen.width + "x" + Screen.height + ")");
        }
        // A touch is also mouse button 0 (Input.simulateMouseWithTouches).
        if (!touched && (Input.touchCount > 0 || Input.GetMouseButtonDown(0)))
        {
            touched = true;
            background.backgroundColor = Color.blue;
            Debug.Log(Tag + "touched");
        }
    }
}
