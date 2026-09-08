# Ensure virtual environment is activated if applicable
python3 -m venv venv
source venv/bin/activate

# Install pandas in the virtual environment
pip install pandas pyarrow

# ========================================================
python3 process_Pokec.py --input soc-pokec-relationships.txt --output processed_data/pokec-relations.csv
# ========================================================

# Quit virtual environment
deactivate

echo ""
echo "========================================"
echo "Notice: This CSV file already follows the requirement of Rya protocol."
echo "No need to do Step0_Client_Data_Process in this case."
echo "========================================"
