COPY Account FROM '${CSV}/account.csv';
COPY Person FROM '${CSV}/person.csv';
COPY Company FROM '${CSV}/company.csv';
COPY Merchant FROM '${CSV}/merchant.csv';
COPY Transfer FROM '${CSV}/transfer.csv';
COPY Owns FROM '${CSV}/owns_person.csv' (from='Person', to='Account');
COPY Owns FROM '${CSV}/owns_company.csv' (from='Company', to='Account');
COPY SignedIn FROM '${CSV}/signed_in.csv';
COPY Withdraw FROM '${CSV}/withdraw.csv';
