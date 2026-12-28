package com.mentalbridge.consultation;

import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

public class RecordingTransactionManager extends AbstractPlatformTransactionManager {

	private int commits;

	@Override
	protected Object doGetTransaction() { return new Object(); }

	@Override
	protected void doBegin(Object transaction, TransactionDefinition definition) { }

	@Override
	protected void doCommit(DefaultTransactionStatus status) { commits++; }

	@Override
	protected void doRollback(DefaultTransactionStatus status) { }

	public int commits() { return commits; }
}
