package dna.net;

import dna.core.MatchList;
import dna.core.PatternReader;
import dna.core.SearchResult;

import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.rmi.registry.LocateRegistry;
import java.rmi.registry.Registry;

/**
 * Cliente distribuído:
 * 1) Submete parâmetros e padrões via Java RMI e recebe um taskId.
 * 2) Transfere o arquivo FASTA e acompanha o andamento / recebe resultados via
 * Socket TCP.
 * 3) Confirma o estado final via Java RMI.
 */
public final class MotifClient {

    /** Mostra as mensagens de andamento e devolve a primeira marca que não seja "STATUS". */
    private static String readStatus(DataInputStream in) throws IOException {
        String tag;
        while ((tag = in.readUTF()).equals("STATUS"))
            System.out.println("[ANDAMENTO] " + in.readUTF());
        return tag;
    }

    public static SearchResult request(String host, int rmiPort, String method, int threads, int maxMis,
            String fastaPath, String patternsPath) throws Exception {
        byte[][] patterns = PatternReader.read(patternsPath);
        String[] patStrings = new String[patterns.length];
        for (int i = 0; i < patterns.length; i++) {
            patStrings[i] = new String(patterns[i], StandardCharsets.US_ASCII);
        }
        long fastaSize = Files.size(Path.of(fastaPath));

        // 1. Submissão via Java RMI
        Registry registry = LocateRegistry.getRegistry(host, rmiPort);
        MotifService service = (MotifService) registry.lookup(MotifService.SERVICE_NAME);
        String taskId = service.submitTask(method, threads, maxMis, patStrings, fastaSize);
        int tcpPort = service.getDataPort();
        System.out.printf("[RMI] Tarefa submetida: %s (conectando em TCP %s:%d)%n", taskId, host, tcpPort);

        // 2. Transferência do FASTA e acompanhamento via Socket TCP
        try (Socket s = new Socket(host, tcpPort);
                DataOutputStream out = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 1 << 20));
                DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 1 << 20))) {

            out.writeUTF(taskId);
            out.flush();

            // espera na fila: o servidor envia "SEND" quando houver vaga
            String tag = readStatus(in);
            if (!tag.equals("SEND"))
                throw new IOException("Servidor: " + tag);

            try (InputStream f = new FileInputStream(fastaPath)) {
                f.transferTo(out);
            }
            out.flush();
            System.out.printf("[TCP] Enviados %,d bytes de FASTA. Aguardando servidor...%n", fastaSize);

            tag = readStatus(in);
            if (!tag.equals("OK"))
                throw new IOException("Servidor: " + tag);

            String desc = in.readUTF();
            long nanos = in.readLong();
            int np = in.readInt();
            byte[][] pats = new byte[np][];
            MatchList[] lists = new MatchList[np];
            for (int p = 0; p < np; p++) {
                pats[p] = in.readUTF().getBytes(StandardCharsets.US_ASCII);
                int c = in.readInt();
                lists[p] = new MatchList();
                for (int i = 0; i < c; i++) {
                    long pos = in.readLong();
                    int mis = in.readByte();
                    lists[p].add(pos, mis);
                }
            }

            // 3. Confirmação do estado final via RMI
            System.out.println("[RMI] Status final: " + service.getStatus(taskId));

            SearchResult r = new SearchResult(pats);
            for (int p = 0; p < np; p++)
                r.matches[p].addAll(lists[p]);
            r.method = "servidor: " + desc;
            r.elapsedNanos = nanos;
            return r;
        }
    }
}