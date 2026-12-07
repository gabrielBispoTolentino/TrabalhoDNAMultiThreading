package dna.net;

import dna.Methods;
import dna.core.FastaReader;
import dna.core.MatchList;
import dna.core.SearchResult;

import java.io.*;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.rmi.RemoteException;
import java.rmi.registry.LocateRegistry;
import java.rmi.registry.Registry;
import java.rmi.server.UnicastRemoteObject;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Servidor coordenador distribuído:
 * - Java RMI: submissão de tarefas (parâmetros + padrões) e consulta de status.
 * - Sockets TCP: transferência do FASTA grande, notificações de andamento e
 * retorno do resultado.
 * - Controle de concorrência: fila FIFO (LinkedBlockingQueue) + limite de
 * tarefas simultâneas.
 */
public final class MotifServer implements MotifService {

    private final int tcpPort;
    private final int maxConcurrent;
    private final AtomicInteger seqId = new AtomicInteger(0);
    private final ConcurrentHashMap<String, TaskRecord> tasks = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor workerPool;
    private final ExecutorService ioPool = Executors.newCachedThreadPool();

    private MotifServer(int tcpPort, int maxConcurrent) {
        this.tcpPort = tcpPort;
        this.maxConcurrent = Math.max(1, maxConcurrent);
        this.workerPool = new ThreadPoolExecutor(
                this.maxConcurrent, this.maxConcurrent,
                0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(),
                r -> new Thread(r, "worker-dna"));
    }

    public static void serve(int tcpPort) throws Exception {
        serve(1099, tcpPort, 2);
    }

    public static void serve(int rmiPort, int tcpPort, int maxConcurrent) throws Exception {
        MotifServer server = new MotifServer(tcpPort, maxConcurrent);
        MotifService stub = (MotifService) UnicastRemoteObject.exportObject(server, 0);

        Registry registry;
        try {
            registry = LocateRegistry.createRegistry(rmiPort);
        } catch (RemoteException e) {
            registry = LocateRegistry.getRegistry(rmiPort);
        }
        registry.rebind(SERVICE_NAME, stub);

        System.out.printf("Servidor coordenador ativo | RMI porta %d (%s) | TCP porta %d | max concorrentes = %d%n",
                rmiPort, SERVICE_NAME, tcpPort, server.maxConcurrent);

        try (ServerSocket ss = new ServerSocket(tcpPort)) {
            while (true) {
                Socket s = ss.accept();
                server.ioPool.submit(() -> server.handleTcp(s));
            }
        }
    }

    @Override
    public String submitTask(String method, int threads, int maxMis, String[] rawPatterns, long fastaSize)
            throws RemoteException {
        if (rawPatterns == null || rawPatterns.length == 0) {
            throw new RemoteException("Lista de padrões vazia.");
        }
        String taskId = "T-" + seqId.incrementAndGet();
        byte[][] patterns = new byte[rawPatterns.length][];
        for (int i = 0; i < rawPatterns.length; i++) {
            patterns[i] = rawPatterns[i].trim().toUpperCase().getBytes(StandardCharsets.US_ASCII);
        }
        TaskRecord rec = new TaskRecord(taskId, method, threads, maxMis, patterns, fastaSize);
        tasks.put(taskId, rec);
        System.out.printf("[%s] Submetida via RMI: método=%s threads=%d padrões=%d fasta=%,d bytes%n",
                taskId, method, threads, patterns.length, fastaSize);
        return taskId;
    }

    @Override
    public TaskStatus getStatus(String taskId) {
        TaskRecord rec = tasks.get(taskId);
        if (rec == null)
            return new TaskStatus(taskId, "UNKNOWN", "Tarefa não encontrada", 0, 0);
        return rec.toStatus();
    }

    @Override
    public int getDataPort() {
        return tcpPort;
    }

    private void handleTcp(Socket s) {
        String who = String.valueOf(s.getRemoteSocketAddress());
        try (s;
                DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 1 << 20));
                DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 1 << 20))) {

            String taskId = in.readUTF();
            TaskRecord task = tasks.get(taskId);
            if (task == null) {
                out.writeUTF("ERR tarefa desconhecida: " + taskId);
                out.flush();
                return;
            }

            // 1. Recebe o FASTA grande via TCP sem fechar o socket
            byte[] seq = FastaReader.read(new LimitedInputStream(in, task.fastaSize));
            System.out.printf("[%s | %s] FASTA recebido (%,d bases). Enfileirando...%n", taskId, who, seq.length);

            // 2. Enfileira no pool limitado (sem risco de deadlock: worker nunca espera a
            // thread de I/O)
            CountDownLatch startedLatch = new CountDownLatch(1);
            CompletableFuture<SearchResult> future = new CompletableFuture<>();

            String queueMsg = String.format("Na fila (em execução: %d/%d, aguardando: %d)",
                    workerPool.getActiveCount(), maxConcurrent, workerPool.getQueue().size());
            task.update("QUEUED", queueMsg);
            out.writeUTF("STATUS");
            out.writeUTF(task.state + " - " + queueMsg);
            out.flush();

            workerPool.submit(() -> {
                try {
                    String runMsg = String.format("Executando %s (ativos: %d/%d)",
                            task.method, workerPool.getActiveCount(), maxConcurrent);
                    task.update("RUNNING", runMsg);
                    System.out.printf("[%s] %s%n", taskId, runMsg);
                    startedLatch.countDown();

                    SearchResult r = Methods.run(task.method, seq, task.patterns, task.maxMis, task.threads);
                    task.finish(r);
                    future.complete(r);
                } catch (Throwable t) {
                    startedLatch.countDown();
                    task.fail(t.getMessage() != null ? t.getMessage() : t.toString());
                    future.completeExceptionally(t);
                }
            });

            // 3. Avisa o cliente assim que a tarefa sair da fila e começar a rodar
            startedLatch.await();
            out.writeUTF("STATUS");
            out.writeUTF(task.state + " - " + task.detail);
            out.flush();

            // 4. Aguarda o resultado e devolve via TCP
            SearchResult r;
            try {
                r = future.get();
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                out.writeUTF("ERR " + (cause != null ? cause.getMessage() : e.getMessage()));
                out.flush();
                return;
            }

            out.writeUTF("OK");
            out.writeUTF(r.method);
            out.writeLong(r.elapsedNanos);
            out.writeInt(task.patterns.length);
            for (int p = 0; p < task.patterns.length; p++) {
                out.writeUTF(new String(task.patterns[p], StandardCharsets.US_ASCII));
                MatchList m = r.matches[p];
                out.writeInt(m.size());
                for (int i = 0; i < m.size(); i++) {
                    out.writeLong(MatchList.position(m.get(i)));
                    out.writeByte(MatchList.mismatches(m.get(i)));
                }
            }
            out.flush();
            System.out.printf("[%s | %s] Concluída: %,d ocorrências em %.2f s%n",
                    taskId, who, r.totalMatches(), r.elapsedNanos / 1e9);

        } catch (Exception e) {
            System.err.println("[" + who + "] erro TCP: " + e.getMessage());
        }
    }

    private static final class TaskRecord {
        final String taskId;
        final String method;
        final int threads;
        final int maxMis;
        final byte[][] patterns;
        final long fastaSize;

        volatile String state = "AWAITING_DATA";
        volatile String detail = "Aguardando envio do FASTA via TCP";
        volatile long elapsedNanos;
        volatile long totalMatches;

        TaskRecord(String taskId, String method, int threads, int maxMis, byte[][] patterns, long fastaSize) {
            this.taskId = taskId;
            this.method = method;
            this.threads = threads;
            this.maxMis = maxMis;
            this.patterns = patterns;
            this.fastaSize = fastaSize;
        }

        void update(String state, String detail) {
            this.state = state;
            this.detail = detail;
        }

        void finish(SearchResult r) {
            this.elapsedNanos = r.elapsedNanos;
            this.totalMatches = r.totalMatches();
            this.detail = String.format("Concluída (%,d ocorrências em %.2f s)", totalMatches, elapsedNanos / 1e9);
            this.state = "DONE";
        }

        void fail(String msg) {
            this.detail = msg;
            this.state = "ERROR";
        }

        TaskStatus toStatus() {
            return new TaskStatus(taskId, state, detail, elapsedNanos, totalMatches);
        }
    }

    /**
     * Lê no máximo {@code remaining} bytes do stream subjacente (sem fechar o
     * socket).
     */
    static final class LimitedInputStream extends FilterInputStream {
        private long remaining;

        LimitedInputStream(InputStream in, long limit) {
            super(in);
            this.remaining = limit;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0)
                return -1;
            int b = super.read();
            if (b >= 0)
                remaining--;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0)
                return -1;
            int n = super.read(b, off, (int) Math.min(len, remaining));
            if (n > 0)
                remaining -= n;
            return n;
        }

        @Override
        public void close() {
            /* não fecha o socket */ }
    }
}