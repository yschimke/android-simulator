module Fastlane
  module Actions
    class AndroidSimulatorScreenshotsAction < Action
      INSTALL_URL = "https://raw.githubusercontent.com/yschimke/android-simulator/main/scripts/install.sh"

      def self.run(params)
        cli = resolve_cli(params[:cli], params[:auto_install])
        cmd = [cli, "store", "update", "--layout", "fastlane"]
        cmd += ["--out", params[:out]] if params[:out]
        cmd += ["--apk", params[:apk]] if params[:apk]
        cmd += ["--no-clean"] unless params[:clean]
        cmd += ["--no-validate"] unless params[:validate]
        cmd << params[:config]
        Actions.sh(*cmd)
      end

      def self.resolve_cli(cli, auto_install)
        return cli if File.executable?(cli)
        which_path = `command -v #{cli} 2>/dev/null`.strip
        return which_path unless which_path.empty?

        local_bin = File.expand_path("~/.local/bin/android-simulator")
        return local_bin if File.executable?(local_bin)

        unless auto_install
          UI.user_error!(
            "android-simulator not found (looked for '#{cli}' and '#{local_bin}'). " \
            "Install it with: curl -fsSL #{INSTALL_URL} | bash"
          )
        end

        UI.message("Installing android-simulator via #{INSTALL_URL}...")
        Actions.sh("curl", "-fsSL", INSTALL_URL, "-o", "/tmp/install-android-simulator.sh")
        Actions.sh("bash", "/tmp/install-android-simulator.sh")
        return local_bin if File.executable?(local_bin)

        cli
      end

      def self.description
        "Capture and validate Google Play Store screenshots using android-simulator"
      end

      def self.available_options
        [
          FastlaneCore::ConfigItem.new(
            key: :config,
            description: "Path to store screenshots manifest or scenario YAML",
            default_value: "store/screenshots.yaml"
          ),
          FastlaneCore::ConfigItem.new(
            key: :apk,
            description: "Optional APK path for single-scenario mode",
            optional: true
          ),
          FastlaneCore::ConfigItem.new(
            key: :out,
            description: "Fastlane Android metadata directory",
            default_value: "fastlane/metadata/android"
          ),
          FastlaneCore::ConfigItem.new(
            key: :clean,
            description: "Prune stale screenshots in updated directories",
            is_string: false,
            default_value: true
          ),
          FastlaneCore::ConfigItem.new(
            key: :validate,
            description: "Validate generated screenshots against Play Store rules",
            is_string: false,
            default_value: true
          ),
          FastlaneCore::ConfigItem.new(
            key: :auto_install,
            description: "Automatically install android-simulator if not already on PATH",
            is_string: false,
            default_value: true
          ),
          FastlaneCore::ConfigItem.new(
            key: :cli,
            description: "Path to android-simulator executable",
            default_value: ENV.fetch("ANDROID_SIMULATOR_CLI", "android-simulator")
          )
        ]
      end

      def self.is_supported?(platform)
        platform == :android
      end
    end
  end
end
