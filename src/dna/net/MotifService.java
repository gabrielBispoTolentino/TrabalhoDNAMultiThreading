package dna.net;

import java.rmi.Remote;
import java.rmi.RemoteException;

/** Interface Java RMI do servidor coordenador de busca de motivos. */
public interface MotifService extends Remote {

    String SERVICE_NAME = "MotifService";

    /**
     * Submete os parâmetros da tarefa e devolve um ID único (os bytes do FASTA
     * seguem via TCP).
     */
    String submitTask(String method, int threads, int maxMis, String[] patterns, long fastaSize)
            throws RemoteException;

    /**
     * Consulta o andamento atual da tarefa (AWAITING_DATA, QUEUED, RECEIVING, RUNNING,
     * DONE, ERROR).
     */
    TaskStatus getStatus(String taskId) throws RemoteException;

    /**
     * Informa a porta TCP onde o cliente deve enviar o arquivo FASTA e receber o
     * resultado.
     */
    int getDataPort() throws RemoteException;
}