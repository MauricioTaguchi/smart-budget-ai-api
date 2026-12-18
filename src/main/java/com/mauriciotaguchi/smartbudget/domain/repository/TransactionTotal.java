package com.mauriciotaguchi.smartbudget.domain.repository;

import com.mauriciotaguchi.smartbudget.domain.model.TransactionType;

import java.math.BigDecimal;

public record TransactionTotal(TransactionType type, BigDecimal amount, long count) {}
