// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

use moke_domain::{CheckpointState, TransferDestination, TransferResult};
use moke_kernel::{
    control::OperationId,
    files::{
        queue::{Failure as TransferProblem, Row as TransferRow},
        transfer::TransferCall,
    },
};

#[uniffi::remote(Enum)]
pub enum TransferProblem {
    Text(String),
    Interrupted,
    Destination { upload: bool, missing: bool },
    Result(TransferResult),
}

#[uniffi::remote(Record)]
pub struct TransferRow {
    pub id: String,
    pub host: String,
    pub label: String,
    pub upload: bool,
    pub path: String,
    pub name: String,
    pub uri: String,
    pub tree: String,
    pub total: Option<i64>,
    pub done: i64,
    pub state: CheckpointState,
    pub error: Option<TransferProblem>,
    pub size: Option<i64>,
    pub modified: Option<i64>,
    pub verified: bool,
    pub uid: Option<u32>,
    pub gid: Option<u32>,
    pub append: bool,
    pub created: i64,
    pub destination: Option<TransferDestination>,
    pub restart: Option<u64>,
}

#[uniffi::remote(Enum)]
pub enum TransferCall {
    Attempt {
        run: u64,
        task: String,
        attempt: u64,
        host: String,
        upload: bool,
        uri: String,
        tree: String,
        name: String,
    },
    Destination {
        host: String,
    },
    Restore {
        run: u64,
    },
    Checkpoint {
        run: u64,
        seq: u64,
        rows: Vec<TransferRow>,
    },
    Explain {
        root: OperationId,
        notice: Option<String>,
    },
    Drain,
}
