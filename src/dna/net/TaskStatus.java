package dna.net;

import java.io.Serializable;

/**
 * Estado de uma tarefa submetida ao servidor coordenador (retornado via RMI).
 */
public final class TaskStatus implements Serializable {
    private static final long serialVersionUID = 1L;

    public final String taskId;
    public final String state; // AWAITING_DATA, QUEUED, RECEIVING, RUNNING, DONE, ERROR
    public final String detail;
    public final long elapsedNanos;
    public final long totalMatches;

    public TaskStatus(String taskId, String state, String detail, long elapsedNanos, long totalMatches) {
        this.taskId = taskId;
        this.state = state;
        this.detail = detail;
        this.elapsedNanos = elapsedNanos;
        this.totalMatches = totalMatches;
    }

    @Override
    public String toString() {
        return String.format("[%s] %s - %s", taskId, state, detail);
    }
}