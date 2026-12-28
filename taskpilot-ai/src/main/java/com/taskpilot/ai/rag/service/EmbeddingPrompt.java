package com.taskpilot.ai.rag.service;

/**
 * Text formats that Google recommends for retrieval with {@code gemini-embedding-2}. The model has no task type
 * parameter, so the task goes into the text itself: https://ai.google.dev/gemini-api/docs/embeddings#task-types-embeddings-2
 */
final class EmbeddingPrompt {

    private EmbeddingPrompt() {
    }

    static String forQuery(String query) {
        return "task: question answering | query: " + query;
    }

    /** The file name is the only title a project document has; it tells apart chunks that say almost the same. */
    static String forDocument(String filename, String chunk) {
        String title = filename == null ? "" : filename.replaceFirst("\\.[^.]*$", "").trim();
        return "title: " + (title.isEmpty() ? "none" : title) + " | text: " + chunk;
    }
}
