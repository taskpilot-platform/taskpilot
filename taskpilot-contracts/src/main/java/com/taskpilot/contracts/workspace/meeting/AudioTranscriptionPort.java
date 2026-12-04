package com.taskpilot.contracts.workspace.meeting;

import java.util.List;

public interface AudioTranscriptionPort {

    record TranscriptionSegment(Integer startSec, Integer endSec, String text) {}

    record TranscriptionResult(String text, String language, List<TranscriptionSegment> segments) {}

    TranscriptionResult transcribe(byte[] audioBytes, String fileName, String contentType, String languageHint);
}
