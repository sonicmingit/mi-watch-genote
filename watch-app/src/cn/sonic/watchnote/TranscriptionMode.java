package cn.sonic.watchnote;

enum TranscriptionMode {
    AUTO("自动"),
    MODEL("讯飞大模型"),
    STANDARD("讯飞标准版");

    final String label;
    TranscriptionMode(String label) {
        this.label = label;
    }

    static TranscriptionMode fromPreference(String value) {
        for (TranscriptionMode mode : values()) {
            if (mode.name().equals(value)) return mode;
        }
        return AUTO;
    }
}
